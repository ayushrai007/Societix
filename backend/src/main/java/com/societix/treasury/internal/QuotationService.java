package com.societix.treasury.internal;

import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.StoredFiles;
import com.societix.platform.files.StoredFiles.OwnerRecord;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.data.PurchaseRequestRepository;
import com.societix.treasury.data.QuotationRepository;
import com.societix.treasury.data.VendorRepository;
import com.societix.treasury.domain.ProcurementException;
import com.societix.treasury.domain.PurchaseRequest;
import com.societix.treasury.domain.Quotation;
import com.societix.treasury.domain.QuotationStatus;
import com.societix.treasury.domain.Vendor;
import com.societix.treasury.procurement.ProcurementQuotations;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Vendor quotations of a purchase request (SOC-115). Every change needs the request to be a draft and
 * moves the request's version, so a submission is always made against the quotations the maker saw.
 * Also the structured rows the copilot's tender comparison reads (SOC-183).
 */
@Service
public class QuotationService implements ProcurementQuotations {

    /** The owner type of a quotation's document in private file storage (SOC-52). */
    static final String FILE_OWNER = "quotation";

    private final TenantSql tenantSql;
    private final PurchaseRequestService requestService;
    private final PurchaseRequestRepository requests;
    private final QuotationRepository quotations;
    private final VendorRepository vendors;
    private final StoredFiles files;
    private final MembershipAccess memberships;

    public QuotationService(
            TenantSql tenantSql,
            PurchaseRequestService requestService,
            PurchaseRequestRepository requests,
            QuotationRepository quotations,
            VendorRepository vendors,
            StoredFiles files,
            MembershipAccess memberships) {
        this.tenantSql = tenantSql;
        this.requestService = requestService;
        this.requests = requests;
        this.quotations = quotations;
        this.vendors = vendors;
        this.files = files;
        this.memberships = memberships;
    }

    /**
     * A quoted line as the maker sends it. The request line it prices is named by {@code requestLineId},
     * or by its current {@code requestLineNo}, which is turned into the line's id when recorded.
     */
    public record LineDetails(
            UUID requestLineId,
            Integer requestLineNo,
            String description,
            String hsnSac,
            BigDecimal qty,
            String uom,
            long rateMinor,
            long discountMinor,
            long cgstMinor,
            long sgstMinor,
            long igstMinor) {}

    public record QuotationDetails(
            String vendorQuoteRef,
            LocalDate quoteDate,
            LocalDate validUntil,
            String paymentTerms,
            String deliveryTerms,
            UUID documentId,
            List<LineDetails> lines) {}

    @Transactional
    public Quotation record(UUID tenantId, UUID userId, UUID requestId, UUID vendorId, QuotationDetails details) {
        tenantSql.setTenant(tenantId);
        PurchaseRequest request = requestService.draftForUpdate(requestId, null);
        Vendor vendor = vendors.find(vendorId).orElseThrow(ProcurementException::vendorNotFound);
        if (!vendor.active()) {
            throw ProcurementException.invalidTransition("The vendor is inactive");
        }
        UUID id = UUID.randomUUID();
        Quotation quotation = build(id, tenantId, request, vendor.id(), userId, details, null);
        attach(tenantId, userId, id, details.documentId(), null);
        try {
            quotations.insert(quotation);
        } catch (DuplicateKeyException exception) {
            throw ProcurementException.duplicateVendor();
        }
        requests.touchTerms(requestId);
        return quotations.find(requestId, id).orElseThrow();
    }

    /** Replaces a quotation's terms and lines; the vendor stays. */
    @Transactional
    public Quotation update(UUID tenantId, UUID userId, UUID requestId, UUID quotationId, long expectedVersion,
            QuotationDetails details) {
        tenantSql.setTenant(tenantId);
        PurchaseRequest request = requestService.draftForUpdate(requestId, null);
        Quotation current = quotationForUpdate(requestId, quotationId, expectedVersion);
        attach(tenantId, userId, quotationId, details.documentId(), current.documentId());
        quotations.replace(build(quotationId, tenantId, request, current.vendorId(), current.recordedBy(), details,
                current));
        requests.touchTerms(requestId);
        return quotations.find(requestId, quotationId).orElseThrow();
    }

    /** Moves a quotation through the comparison; at most one is selected. */
    @Transactional
    public Quotation changeStatus(UUID tenantId, UUID requestId, UUID quotationId, long expectedVersion,
            QuotationStatus status) {
        tenantSql.setTenant(tenantId);
        requestService.draftForUpdate(requestId, null);
        Quotation current = quotationForUpdate(requestId, quotationId, expectedVersion);
        if (current.status() == status) {
            return current;
        }
        if (status == QuotationStatus.SELECTED && current.needsReconfirmation()) {
            throw ProcurementException.invalidTransition("The quotation prices request lines that were removed or "
                    + "changed; reconfirm it or update its lines before selecting it");
        }
        if (status == QuotationStatus.SELECTED && quotations.forRequest(requestId).stream()
                .anyMatch(other -> other.status() == QuotationStatus.SELECTED)) {
            throw ProcurementException.invalidTransition(
                    "Another quotation is already selected; move it back to shortlisted first");
        }
        quotations.updateStatus(quotationId, status);
        requests.touchTerms(requestId);
        return quotations.find(requestId, quotationId).orElseThrow();
    }

    /**
     * Confirms, after the request's lines changed, that the vendor's prices still stand for the lines
     * the quotation prices. Refused while it prices a removed line: its lines must then be updated.
     */
    @Transactional
    public Quotation reconfirm(UUID tenantId, UUID requestId, UUID quotationId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        PurchaseRequest request = requestService.draftForUpdate(requestId, null);
        Quotation current = quotationForUpdate(requestId, quotationId, expectedVersion);
        if (!current.needsReconfirmation()) {
            return current;
        }
        List<UUID> currentLines = request.lines().stream().map(PurchaseRequest.Line::id).toList();
        if (current.lines().stream().anyMatch(line -> line.requestLineId() != null
                && !currentLines.contains(line.requestLineId()))) {
            throw ProcurementException.invalidTransition("The quotation prices a request line that was removed; "
                    + "update its lines instead of reconfirming it");
        }
        quotations.reconfirm(quotationId);
        requests.touchTerms(requestId);
        return quotations.find(requestId, quotationId).orElseThrow();
    }

    @Transactional(readOnly = true)
    public List<Quotation> list(UUID tenantId, UUID requestId) {
        tenantSql.setTenant(tenantId);
        requests.find(requestId).orElseThrow(ProcurementException::notFound);
        return quotations.forRequest(requestId);
    }

    /** A 5-minute download link for the quotation's document; the grant is logged for the requester. */
    @Transactional
    public StoredFiles.DownloadGrant document(UUID tenantId, UUID requestId, UUID quotationId) {
        tenantSql.setTenant(tenantId);
        Quotation quotation = quotations.find(requestId, quotationId)
                .orElseThrow(ProcurementException::quotationNotFound);
        if (quotation.documentId() == null) {
            throw ProcurementException.documentNotFound();
        }
        return files.grant(tenantId, quotation.documentId(), new OwnerRecord(FILE_OWNER, quotationId));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<RequestQuotations> quotationsFor(UUID tenantId, UUID requestId) {
        tenantSql.setTenant(tenantId);
        return requests.find(requestId).map(request -> new RequestQuotations(request.id(), request.number(),
                request.title(), request.kind().name(), request.status().name(), request.revision(),
                request.lines().stream().map(line -> new RequestLineRow(line.id(), line.lineNo(), line.description(),
                        line.qty(), line.uom(), line.estRateMinor(), line.estAmountMinor(), line.hsnSac())).toList(),
                quotations.forRequest(requestId).stream().map(QuotationService::row).toList()));
    }

    private static QuotationRow row(Quotation quotation) {
        return new QuotationRow(quotation.id(), quotation.vendorId(), quotation.vendorName(),
                quotation.vendorQuoteRef(), quotation.quoteDate(), quotation.validUntil(), quotation.paymentTerms(),
                quotation.deliveryTerms(), quotation.amountMinor(), quotation.gstMinor(), quotation.totalMinor(),
                quotation.status().name(), quotation.needsReconfirmation(), quotation.documentId() != null,
                quotation.lines().stream().map(line -> new QuotationLineRow(line.lineNo(), line.requestLineId(),
                        line.requestLineNo(),
                        line.description(), line.hsnSac(), line.qty(), line.uom(), line.rateMinor(),
                        line.discountMinor(), line.taxableMinor(), line.cgstMinor(), line.sgstMinor(), line.igstMinor(),
                        line.lineTotalMinor())).toList());
    }

    private Quotation quotationForUpdate(UUID requestId, UUID quotationId, long expectedVersion) {
        Quotation current = quotations.findForUpdate(requestId, quotationId)
                .orElseThrow(ProcurementException::quotationNotFound);
        if (current.version() != expectedVersion) {
            throw ProcurementException.staleVersion("quotation", current.version());
        }
        return current;
    }

    /** Makes the quotation the owner of a newly named document; the uploader must be the caller. */
    private void attach(UUID tenantId, UUID userId, UUID quotationId, UUID documentId, UUID currentDocumentId) {
        if (documentId == null || documentId.equals(currentDocumentId)) {
            return;
        }
        UUID membership = memberships.approvedMembershipOf(tenantId, userId)
                .orElseThrow(() -> new AccessDeniedException("An approved society membership is required"));
        files.attach(tenantId, documentId, FilePurpose.CONTRACT, new OwnerRecord(FILE_OWNER, quotationId), membership);
    }

    /** The current request line a quoted line names by id or position, if it names one. */
    private static PurchaseRequest.Line pricedLine(PurchaseRequest request, LineDetails line) {
        if (line.requestLineId() == null && line.requestLineNo() == null) {
            return null;
        }
        PurchaseRequest.Line priced = request.lines().stream()
                .filter(candidate -> line.requestLineId() != null
                        ? candidate.id().equals(line.requestLineId())
                        : candidate.lineNo() == line.requestLineNo())
                .findFirst()
                .orElseThrow(() -> ProcurementException.invalid((line.requestLineId() != null
                        ? "requestLineId " + line.requestLineId() : "requestLineNo " + line.requestLineNo())
                        + " is not a current line of the purchase request"));
        if (line.requestLineNo() != null && priced.lineNo() != line.requestLineNo()) {
            throw ProcurementException.invalid("requestLineId and requestLineNo name different request lines");
        }
        return priced;
    }

    private static Quotation build(UUID id, UUID tenantId, PurchaseRequest request, UUID vendorId, UUID recordedBy,
            QuotationDetails details, Quotation current) {
        if (details.validUntil() != null && details.validUntil().isBefore(details.quoteDate())) {
            throw ProcurementException.invalid("validUntil cannot be before quoteDate");
        }
        if (details.lines() == null || details.lines().isEmpty()
                || details.lines().size() > PurchaseRequestService.MAX_LINES) {
            throw ProcurementException.invalid(
                    "A quotation needs between 1 and " + PurchaseRequestService.MAX_LINES + " lines");
        }
        List<Quotation.Line> lines = new ArrayList<>();
        long amount = 0;
        long gst = 0;
        for (int index = 0; index < details.lines().size(); index++) {
            LineDetails line = Objects.requireNonNull(details.lines().get(index));
            BigDecimal qty = PurchaseRequestService.quantity(line.qty());
            PurchaseRequest.Line priced = pricedLine(request, line);
            long taxable = PurchaseRequest.amount(qty, line.rateMinor()) - line.discountMinor();
            if (taxable < 0) {
                throw ProcurementException.invalid("A line's discount cannot be more than its amount");
            }
            if (line.igstMinor() > 0 && (line.cgstMinor() > 0 || line.sgstMinor() > 0)) {
                throw ProcurementException.invalid("A line has CGST and SGST, or IGST, never both");
            }
            long lineGst = Math.addExact(Math.addExact(line.cgstMinor(), line.sgstMinor()), line.igstMinor());
            lines.add(new Quotation.Line(index + 1, priced == null ? null : priced.id(),
                    priced == null ? null : priced.lineNo(), line.description().strip(),
                    PurchaseRequestService.blankToNull(line.hsnSac()), qty, line.uom().strip(), line.rateMinor(),
                    line.discountMinor(), taxable, line.cgstMinor(), line.sgstMinor(), line.igstMinor(),
                    taxable + lineGst));
            amount = Math.addExact(amount, taxable);
            gst = Math.addExact(gst, lineGst);
        }
        return new Quotation(id, tenantId, request.id(), vendorId, null,
                PurchaseRequestService.blankToNull(details.vendorQuoteRef()), details.quoteDate(), details.validUntil(),
                PurchaseRequestService.blankToNull(details.paymentTerms()),
                PurchaseRequestService.blankToNull(details.deliveryTerms()),
                details.documentId() != null ? details.documentId() : current == null ? null : current.documentId(),
                amount, gst, amount + gst, current == null ? QuotationStatus.RECEIVED : current.status(), false,
                recordedBy,
                current == null ? PurchaseRequestService.now() : current.createdAt(), 0, lines);
    }
}
