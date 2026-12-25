package com.societix.treasury.api;

import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import com.societix.treasury.data.VendorBillRepository;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.domain.VendorBill;
import com.societix.treasury.domain.VendorBillException;
import com.societix.treasury.domain.VendorBillStatus;
import com.societix.treasury.internal.VendorBillService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Vendor bills (SOC-113): the treasurer records a vendor's invoice, a committee member who did not
 * record it approves it, and payouts then pay it. Also the vendor's outstanding bills and the ageing
 * report of what the society owes its vendors.
 */
@RestController
public class VendorBillController {

    private static final String READERS = "hasAnyRole('TREASURER', 'COMMITTEE_MEMBER', 'SECRETARY', 'AUDITOR')";
    private static final int MAX_SIZE = 100;

    private final VendorBillService bills;
    private final IdempotentCommands idempotent;

    public VendorBillController(VendorBillService bills, IdempotentCommands idempotent) {
        this.bills = bills;
        this.idempotent = idempotent;
    }

    public record CreateVendorBillRequest(
            @NotNull UUID vendorId,
            @NotBlank @Size(max = 100) String vendorInvoiceNo,
            @NotNull LocalDate billDate,
            @NotNull LocalDate dueOn,
            UUID poId,
            @Positive long grossMinor,
            @PositiveOrZero long gstInputMinor,
            @Pattern(regexp = "^[0-9]{3}[A-Z]{0,3}$") String tdsSection,
            @PositiveOrZero long tdsMinor,
            @Positive Long expenseAccountId,
            @Size(max = 500) String description) {}

    public record CancelVendorBillRequest(@NotBlank @Size(max = 500) String reason) {}

    public record VendorBillResponse(
            UUID id,
            UUID vendorId,
            String vendorInvoiceNo,
            LocalDate billDate,
            LocalDate dueOn,
            UUID poId,
            long grossMinor,
            long gstInputMinor,
            String tdsSection,
            long tdsMinor,
            long payableMinor,
            long expenseAccountId,
            long payableAccountId,
            VendorBillStatus status,
            String description,
            UUID makerId,
            UUID checkerId,
            Instant approvedAt,
            UUID ledgerTransactionId,
            UUID cancelledBy,
            Instant cancelledAt,
            String cancelReason,
            UUID reversalTransactionId,
            Instant createdAt,
            long version) {

        static VendorBillResponse from(VendorBill bill) {
            return new VendorBillResponse(bill.id(), bill.vendorId(), bill.vendorInvoiceNo(), bill.billDate(),
                    bill.dueOn(), bill.poId(), bill.grossMinor(), bill.gstInputMinor(), bill.tdsSection(),
                    bill.tdsMinor(), bill.payableMinor(), bill.expenseAccountId(), bill.payableAccountId(),
                    bill.status(), bill.description(), bill.makerId(), bill.checkerId(), bill.approvedAt(),
                    bill.transactionId(), bill.cancelledBy(), bill.cancelledAt(), bill.cancelReason(),
                    bill.reversalTransactionId(), bill.createdAt(), bill.version());
        }
    }

    public record VendorBillDetailResponse(VendorBillResponse bill, List<VendorBillRepository.BillPayment> payments) {}

    public record VendorBillPageResponse(List<VendorBillResponse> items, int page, int size) {}

    public record OpenBillResponse(
            VendorBillResponse bill, long paidMinor, long inPaymentMinor, long outstandingMinor) {}

    public record OutstandingResponse(
            UUID vendorId, long outstandingMinor, long inPaymentMinor, List<OpenBillResponse> bills) {}

    public record AgeingBuckets(long notDueMinor, long days1To30Minor, long days31To60Minor,
            long days61To90Minor, long over90Minor) {

        static AgeingBuckets of(long[] buckets) {
            return new AgeingBuckets(buckets[0], buckets[1], buckets[2], buckets[3], buckets[4]);
        }
    }

    public record AgeingVendorRow(UUID vendorId, String vendorName, AgeingBuckets buckets, long totalMinor) {}

    public record VendorAgeingResponse(
            LocalDate asOf, List<AgeingVendorRow> vendors, AgeingBuckets totals, long totalMinor) {}

    @PostMapping("/api/v1/vendor-bills")
    @PreAuthorize("hasRole('TREASURER')")
    public ResponseEntity<VendorBillResponse> record(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateVendorBillRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID maker = claim(jwt);
        return idempotent.run(tenant, "POST /api/v1/vendor-bills", idempotencyKey, List.of(maker, request),
                VendorBillResponse.class, () -> {
                    VendorBill bill = bills.record(tenant, maker, idempotencyKey, new VendorBillService.BillDetails(
                            request.vendorId(), request.vendorInvoiceNo(), request.billDate(), request.dueOn(),
                            request.poId(), request.grossMinor(), request.gstInputMinor(), request.tdsSection(),
                            request.tdsMinor(), request.expenseAccountId(), request.description()));
                    return ResponseEntity.created(URI.create("/api/v1/vendor-bills/" + bill.id()))
                            .body(VendorBillResponse.from(bill));
                });
    }

    @GetMapping("/api/v1/vendor-bills")
    @PreAuthorize(READERS)
    public VendorBillPageResponse list(
            @RequestParam(required = false) UUID vendorId,
            @RequestParam(required = false) VendorBillStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        if (page < 0 || size < 1 || size > MAX_SIZE) {
            throw VendorBillException.invalid("page must not be negative and size must be between 1 and " + MAX_SIZE);
        }
        return new VendorBillPageResponse(bills.page(RequestTenantContext.require(), vendorId, status, page, size)
                .stream().map(VendorBillResponse::from).toList(), page, size);
    }

    @GetMapping("/api/v1/vendor-bills/{billId}")
    @PreAuthorize(READERS)
    public VendorBillDetailResponse get(@PathVariable UUID billId) {
        UUID tenant = RequestTenantContext.require();
        return new VendorBillDetailResponse(VendorBillResponse.from(bills.get(tenant, billId)),
                bills.payments(tenant, billId));
    }

    @PostMapping("/api/v1/vendor-bills/{billId}/approve")
    @PreAuthorize("hasRole('COMMITTEE_MEMBER')")
    public ResponseEntity<VendorBillResponse> approve(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID billId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        UUID tenant = RequestTenantContext.require();
        UUID checker = claim(jwt);
        long expectedVersion = ExpectedVersion.fromIfMatch(ifMatch);
        return idempotent.run(tenant, "POST /api/v1/vendor-bills/{id}/approve", idempotencyKey,
                List.of(checker, billId, expectedVersion), VendorBillResponse.class,
                () -> ResponseEntity.ok(VendorBillResponse.from(bills.approve(tenant, checker, billId, expectedVersion))));
    }

    @PostMapping("/api/v1/vendor-bills/{billId}/cancel")
    @PreAuthorize("hasRole('TREASURER')")
    public ResponseEntity<VendorBillResponse> cancel(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID billId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @Valid @RequestBody CancelVendorBillRequest body) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = claim(jwt);
        long expectedVersion = ExpectedVersion.fromIfMatch(ifMatch);
        return idempotent.run(tenant, "POST /api/v1/vendor-bills/{id}/cancel", idempotencyKey,
                List.of(actor, billId, expectedVersion, body.reason()), VendorBillResponse.class,
                () -> ResponseEntity.ok(VendorBillResponse.from(
                        bills.cancel(tenant, actor, billId, expectedVersion, body.reason()))));
    }

    /** The vendor's approved bills that are not fully paid, with what is paid and what is on its way. */
    @GetMapping("/api/v1/vendors/{vendorId}/outstanding")
    @PreAuthorize(READERS)
    public OutstandingResponse outstanding(@PathVariable UUID vendorId) {
        VendorBillService.Outstanding outstanding = bills.outstanding(RequestTenantContext.require(), vendorId);
        return new OutstandingResponse(outstanding.vendorId(), outstanding.outstandingMinor(),
                outstanding.inPaymentMinor(), outstanding.bills().stream().map(open -> new OpenBillResponse(
                        VendorBillResponse.from(open.bill()), open.paidMinor(), open.inPaymentMinor(),
                        open.outstandingMinor())).toList());
    }

    /** What the society owes each vendor on {@code asOf} (today by default), by days past due. */
    @GetMapping("/api/v1/ledger/reports/vendor-ageing")
    @PreAuthorize(READERS)
    public VendorAgeingResponse ageing(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        VendorBillService.Ageing ageing = bills.ageing(RequestTenantContext.require(), asOf);
        return new VendorAgeingResponse(ageing.asOf(), ageing.vendors().stream().map(row -> new AgeingVendorRow(
                row.vendorId(), row.vendorName(), AgeingBuckets.of(row.bucketsMinor()), row.totalMinor())).toList(),
                AgeingBuckets.of(ageing.bucketsMinor()), ageing.totalMinor());
    }

    private static UUID claim(Jwt jwt) {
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
