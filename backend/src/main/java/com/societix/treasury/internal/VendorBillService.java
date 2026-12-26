package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.PurchaseOrderRepository;
import com.societix.treasury.data.VendorBillLedgerRepository;
import com.societix.treasury.data.VendorBillRepository;
import com.societix.treasury.data.VendorBillRepository.OpenBill;
import com.societix.treasury.data.VendorRepository;
import com.societix.treasury.domain.AccountingCalendar;
import com.societix.treasury.domain.AccountingPeriodConflictException;
import com.societix.treasury.domain.EntryKind;
import com.societix.treasury.domain.PostingPeriod;
import com.societix.treasury.domain.PostingSource;
import com.societix.treasury.domain.Vendor;
import com.societix.treasury.domain.VendorBill;
import com.societix.treasury.domain.VendorBillException;
import com.societix.treasury.domain.VendorBillStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Vendor bills (SOC-113). A treasurer records a vendor's invoice as a draft; a committee member who did
 * not record it approves it, which posts the accrual journal. Payouts against bills then settle what
 * the bill made payable ({@link PayoutService}), and the bill's paid status follows its executed payouts.
 */
@Service
public class VendorBillService {

    private final TenantSql tenantSql;
    private final VendorBillRepository bills;
    private final VendorBillLedgerRepository ledger;
    private final VendorRepository vendors;
    private final AccountingPeriodService periods;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final PurchaseOrderRepository orders;
    private final Clock clock = Clock.systemUTC();

    public VendorBillService(
            TenantSql tenantSql,
            VendorBillRepository bills,
            VendorBillLedgerRepository ledger,
            VendorRepository vendors,
            AccountingPeriodService periods,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            PurchaseOrderRepository orders) {
        this.tenantSql = tenantSql;
        this.bills = bills;
        this.ledger = ledger;
        this.vendors = vendors;
        this.periods = periods;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
        this.orders = orders;
    }

    public record BillDetails(
            UUID vendorId,
            String vendorInvoiceNo,
            LocalDate billDate,
            LocalDate dueOn,
            UUID poId,
            long grossMinor,
            long gstInputMinor,
            String tdsSection,
            long tdsMinor,
            Long expenseAccountId,
            String description) {}

    @Transactional
    public VendorBill record(UUID tenantId, UUID makerId, String idempotencyKey, BillDetails details) {
        tenantSql.setTenant(tenantId);
        String key = key(idempotencyKey);
        var existing = bills.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            return matching(existing.get(), makerId, details);
        }
        Vendor vendor = vendors.find(details.vendorId()).orElseThrow(VendorBillException::vendorNotFound);
        if (!vendor.active()) {
            throw VendorBillException.invalidTransition("The vendor is inactive");
        }
        if (details.poId() != null) {
            checkOrder(details);
        }
        String invoiceNo = details.vendorInvoiceNo().trim();
        String section = details.tdsSection() != null ? details.tdsSection()
                : details.tdsMinor() > 0 ? vendor.tdsSectionDefault() : null;
        String invalid = VendorBill.invalidAmounts(details.billDate(), details.dueOn(), details.grossMinor(),
                details.gstInputMinor(), section, details.tdsMinor());
        if (invalid != null) {
            throw VendorBillException.invalid(invalid);
        }
        long expenseAccount;
        if (details.expenseAccountId() != null) {
            if (!ledger.isActive(details.expenseAccountId(), "EXPENSE")) {
                throw VendorBillException.invalid("expenseAccountId is not an active expense account of the society");
            }
            expenseAccount = details.expenseAccountId();
        } else {
            expenseAccount = ledger.activeAccount("5000").orElseThrow(
                    () -> VendorBillException.invalidTransition("The society has no vendor expense account"));
        }
        long payableAccount = vendor.payableAccountId() != null ? vendor.payableAccountId()
                : ledger.activeAccount("2000").orElseThrow(
                        () -> VendorBillException.invalidTransition("The society has no vendors payable account"));

        Instant now = Instant.now();
        VendorBill bill = new VendorBill(UUID.randomUUID(), tenantId, vendor.id(), invoiceNo, details.billDate(),
                details.dueOn(), details.poId(), details.grossMinor(), details.gstInputMinor(), section,
                details.tdsMinor(),
                details.grossMinor() + details.gstInputMinor() - details.tdsMinor(), expenseAccount, payableAccount,
                VendorBillStatus.DRAFT, blankToNull(details.description()), makerId, null, null, null, null, null,
                null, null, key, now, 0);
        try {
            if (!bills.insert(bill)) {
                return matching(bills.findByIdempotencyKey(key).orElseThrow(VendorBillException::idempotencyConflict),
                        makerId, details);
            }
        } catch (DuplicateKeyException exception) {
            throw VendorBillException.duplicateInvoice();
        }
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.BILL_RECORDED, event(bill)));
        return bill;
    }

    /** Approval books the bill: expense and input GST against TDS payable and the vendor's payable. */
    @Transactional
    public VendorBill approve(UUID tenantId, UUID checkerId, UUID billId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        VendorBill current = bills.findForUpdate(billId).orElseThrow(VendorBillException::notFound);
        if (current.status() != VendorBillStatus.DRAFT) {
            if (current.status() != VendorBillStatus.CANCELLED && checkerId.equals(current.checkerId())) {
                return current;
            }
            throw VendorBillException.invalidTransition("Only a draft bill can be approved");
        }
        requireVersion(current, expectedVersion);
        if (checkerId.equals(current.makerId())) {
            throw VendorBillException.makerChecker();
        }
        PostingPeriod period;
        try {
            period = periods.resolveForPosting(tenantId, current.billDate(), EntryKind.ORDINARY, PostingSource.USER);
        } catch (AccountingPeriodConflictException exception) {
            throw VendorBillException.periodClosed("No open accounting period contains the bill date");
        }
        UUID transactionId = ledger.accrue(current, period, "user:" + checkerId);
        Instant now = Instant.now();
        VendorBill approved = with(current, VendorBillStatus.APPROVED, checkerId, now, transactionId, null, null, null,
                null);
        bills.saveApproval(approved);
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.BILL_APPROVED, event(approved)));
        return bills.find(billId).orElseThrow();
    }

    /** A draft is withdrawn; an approved bill with no payout against it is reversed today. */
    @Transactional
    public VendorBill cancel(UUID tenantId, UUID actorId, UUID billId, long expectedVersion, String reason) {
        tenantSql.setTenant(tenantId);
        if (reason == null || reason.isBlank()) {
            throw VendorBillException.invalid("reason is required to cancel a bill");
        }
        VendorBill current = bills.findForUpdate(billId).orElseThrow(VendorBillException::notFound);
        if (current.status() == VendorBillStatus.CANCELLED) {
            return current;
        }
        requireVersion(current, expectedVersion);
        if (current.status() != VendorBillStatus.DRAFT && current.status() != VendorBillStatus.APPROVED) {
            throw VendorBillException.invalidTransition("A bill that is partly or fully paid cannot be cancelled");
        }
        if (bills.hasLivePayout(billId)) {
            throw VendorBillException.invalidTransition(
                    "A payout is against this bill; reject or cancel the payout first");
        }
        UUID reversal = null;
        if (current.status() == VendorBillStatus.APPROVED) {
            PostingPeriod period;
            try {
                period = periods.resolveForPosting(tenantId, AccountingCalendar.today(clock), EntryKind.ORDINARY,
                        PostingSource.USER);
            } catch (AccountingPeriodConflictException exception) {
                throw VendorBillException.periodClosed("No open accounting period accepts the reversal");
            }
            reversal = ledger.reverse(current, period, "user:" + actorId, reason.trim());
        }
        VendorBill cancelled = with(current, VendorBillStatus.CANCELLED, current.checkerId(), current.approvedAt(),
                current.transactionId(), actorId, Instant.now(), reason.trim(), reversal);
        bills.saveCancellation(cancelled);
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.BILL_CANCELLED, event(cancelled)));
        return bills.find(billId).orElseThrow();
    }

    @Transactional(readOnly = true)
    public VendorBill get(UUID tenantId, UUID billId) {
        tenantSql.setTenant(tenantId);
        return bills.find(billId).orElseThrow(VendorBillException::notFound);
    }

    @Transactional(readOnly = true)
    public List<VendorBillRepository.BillPayment> payments(UUID tenantId, UUID billId) {
        tenantSql.setTenant(tenantId);
        return bills.payments(billId);
    }

    @Transactional(readOnly = true)
    public List<VendorBill> page(UUID tenantId, UUID vendorId, VendorBillStatus status, int page, int size) {
        tenantSql.setTenant(tenantId);
        return bills.page(vendorId, status, page * size, size);
    }

    @Transactional(readOnly = true)
    public List<VendorBillRepository.Allocation> allocations(UUID tenantId, UUID payoutId) {
        tenantSql.setTenant(tenantId);
        return bills.allocations(payoutId);
    }

    public record Outstanding(UUID vendorId, long outstandingMinor, long inPaymentMinor, List<OpenBill> bills) {}

    @Transactional(readOnly = true)
    public Outstanding outstanding(UUID tenantId, UUID vendorId) {
        tenantSql.setTenant(tenantId);
        vendors.find(vendorId).orElseThrow(VendorBillException::vendorNotFound);
        List<OpenBill> open = bills.openBills(vendorId);
        return new Outstanding(vendorId, open.stream().mapToLong(OpenBill::outstandingMinor).sum(),
                open.stream().mapToLong(OpenBill::inPaymentMinor).sum(), open);
    }

    /** Outstanding by days past due: not yet due, 1-30, 31-60, 61-90 and over 90. */
    public record AgeingRow(UUID vendorId, String vendorName, long[] bucketsMinor, long totalMinor) {}

    public record Ageing(LocalDate asOf, List<AgeingRow> vendors, long[] bucketsMinor, long totalMinor) {}

    @Transactional(readOnly = true)
    public Ageing ageing(UUID tenantId, LocalDate asOf) {
        tenantSql.setTenant(tenantId);
        LocalDate date = asOf != null ? asOf : AccountingCalendar.today(clock);
        Map<UUID, long[]> byVendor = new LinkedHashMap<>();
        for (OpenBill open : bills.openBillsAsOf(date)) {
            long left = open.outstandingMinor();
            if (left <= 0) {
                continue;
            }
            long overdue = ChronoUnit.DAYS.between(open.bill().dueOn(), date);
            int bucket = overdue <= 0 ? 0 : overdue <= 30 ? 1 : overdue <= 60 ? 2 : overdue <= 90 ? 3 : 4;
            byVendor.computeIfAbsent(open.bill().vendorId(), ignored -> new long[5])[bucket] += left;
        }
        long[] totals = new long[5];
        List<AgeingRow> rows = new ArrayList<>();
        for (Map.Entry<UUID, long[]> row : byVendor.entrySet()) {
            long sum = 0;
            for (int index = 0; index < 5; index++) {
                totals[index] += row.getValue()[index];
                sum += row.getValue()[index];
            }
            String name = vendors.find(row.getKey()).map(Vendor::displayName).orElse("");
            rows.add(new AgeingRow(row.getKey(), name, row.getValue(), sum));
        }
        rows.sort((left, right) -> left.vendorName().compareToIgnoreCase(right.vendorName()));
        long total = 0;
        for (long bucket : totals) {
            total += bucket;
        }
        return new Ageing(date, rows, totals, total);
    }

    /**
     * A bill names an issued purchase order (SOC-115) of its own vendor, and the order's bills that are
     * not cancelled, with this one, add up to no more than the order's total including GST. The vendor and
     * the total are those of the last issued revision: an amendment that is a draft or waits for approval
     * counts only once it is issued. The order is locked, as it is while an amendment is issued, so two
     * bills, or a bill and a smaller amendment, cannot pass the check together. The database checks the
     * same when the bill is stored.
     */
    private void checkOrder(BillDetails details) {
        var order = orders.findForUpdate(details.poId())
                .orElseThrow(() -> VendorBillException.invalid("poId is not a purchase order of the society"));
        var issued = orders.issuedTerms(order.id());
        if (!issued.map(PurchaseOrderRepository.IssuedTerms::vendorId).orElse(order.vendorId())
                .equals(details.vendorId())) {
            throw VendorBillException.invalid("The purchase order is from another vendor");
        }
        if (issued.isEmpty() || order.status() == com.societix.treasury.domain.PurchaseOrderStatus.CANCELLED) {
            throw VendorBillException.invalidTransition("Only an issued purchase order can be billed");
        }
        long billed = Math.addExact(orders.billedMinor(order.id()),
                Math.addExact(details.grossMinor(), details.gstInputMinor()));
        long total = issued.get().totalMinor();
        if (billed > total) {
            throw VendorBillException.invalidTransition("The purchase order's bills would come to " + billed
                    + " paise, more than its total of " + total + " in issued revision " + issued.get().revision());
        }
    }

    private VendorBill matching(VendorBill existing, UUID makerId, BillDetails details) {
        boolean same = existing.makerId().equals(makerId)
                && existing.vendorId().equals(details.vendorId())
                && existing.vendorInvoiceNo().equals(details.vendorInvoiceNo().trim())
                && existing.billDate().equals(details.billDate())
                && existing.dueOn().equals(details.dueOn())
                && existing.grossMinor() == details.grossMinor()
                && existing.gstInputMinor() == details.gstInputMinor()
                && existing.tdsMinor() == details.tdsMinor()
                && (details.tdsSection() == null || details.tdsSection().equals(existing.tdsSection()))
                && (details.expenseAccountId() == null || details.expenseAccountId() == existing.expenseAccountId())
                && Objects.equals(existing.description(), blankToNull(details.description()))
                && Objects.equals(existing.poId(), details.poId());
        if (!same) {
            throw VendorBillException.idempotencyConflict();
        }
        return existing;
    }

    private static VendorBill with(
            VendorBill bill,
            VendorBillStatus status,
            UUID checkerId,
            Instant approvedAt,
            UUID transactionId,
            UUID cancelledBy,
            Instant cancelledAt,
            String reason,
            UUID reversal) {
        return new VendorBill(bill.id(), bill.tenantId(), bill.vendorId(), bill.vendorInvoiceNo(), bill.billDate(),
                bill.dueOn(), bill.poId(), bill.grossMinor(), bill.gstInputMinor(), bill.tdsSection(), bill.tdsMinor(),
                bill.payableMinor(), bill.expenseAccountId(), bill.payableAccountId(), status, bill.description(),
                bill.makerId(), checkerId, approvedAt, transactionId, cancelledBy, cancelledAt, reason, reversal,
                bill.idempotencyKey(), bill.createdAt(), bill.version());
    }

    private static void requireVersion(VendorBill bill, long expectedVersion) {
        if (bill.version() != expectedVersion) {
            throw VendorBillException.staleVersion(bill.version());
        }
    }

    private static String key(String value) {
        if (value == null || value.isBlank() || value.length() > 200) {
            throw VendorBillException.invalid("Idempotency-Key must contain between 1 and 200 characters");
        }
        return value.trim();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private ObjectNode event(VendorBill bill) {
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("billId", bill.id().toString())
                .put("vendorId", bill.vendorId().toString())
                .put("status", bill.status().name())
                .put("billDate", bill.billDate().toString())
                .put("dueOn", bill.dueOn().toString())
                .put("grossMinor", bill.grossMinor())
                .put("gstInputMinor", bill.gstInputMinor())
                .put("tdsMinor", bill.tdsMinor())
                .put("payableMinor", bill.payableMinor());
        if (bill.transactionId() != null) {
            payload.put("ledgerTransactionId", bill.transactionId().toString());
        }
        if (bill.reversalTransactionId() != null) {
            payload.put("reversalTransactionId", bill.reversalTransactionId().toString());
        }
        return payload;
    }
}
