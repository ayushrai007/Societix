package com.societix.treasury.internal;

import com.societix.platform.approval.ApprovalConflictException;
import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalEngine;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.approval.ApprovalRoundStatus;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.jobs.BusinessCalendar;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.settings.SettingKey;
import com.societix.platform.settings.SocietySettings;
import com.societix.treasury.data.PurchaseOrderRepository;
import com.societix.treasury.data.PurchaseRequestRepository;
import com.societix.treasury.data.QuotationRepository;
import com.societix.treasury.data.VendorRepository;
import com.societix.treasury.domain.ProcurementException;
import com.societix.treasury.domain.PurchaseRequest;
import com.societix.treasury.domain.PurchaseRequestKind;
import com.societix.treasury.domain.PurchaseRequestPriority;
import com.societix.treasury.domain.PurchaseRequestRevision;
import com.societix.treasury.domain.PurchaseRequestStatus;
import com.societix.treasury.domain.Quotation;
import com.societix.treasury.domain.QuotationStatus;
import com.societix.treasury.domain.Vendor;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Purchase requests (SOC-115). A maker raises and edits a draft; submission freezes its lines and
 * every quotation in a revision and opens an approval round ({@link #SUBJECT_TYPE}) that pins the
 * policy version current at that moment. A decision from the approvals inbox runs through
 * {@link #decide}: the last approval approves the request, a rejection returns it to draft as the next
 * revision. Every command locks the request first, then the approval subject.
 */
@Service
public class PurchaseRequestService {

    public static final String SUBJECT_TYPE = "PURCHASE_REQUEST";
    static final int MAX_LINES = 100;

    private final TenantSql tenantSql;
    private final PurchaseRequestRepository requests;
    private final QuotationRepository quotations;
    private final VendorRepository vendors;
    private final ApprovalEngine approvals;
    private final SocietySettings settings;
    private final BusinessCalendar calendar;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final PurchaseOrderRepository orders;

    public PurchaseRequestService(
            TenantSql tenantSql,
            PurchaseRequestRepository requests,
            QuotationRepository quotations,
            VendorRepository vendors,
            ApprovalEngine approvals,
            SocietySettings settings,
            BusinessCalendar calendar,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            PurchaseOrderRepository orders) {
        this.tenantSql = tenantSql;
        this.requests = requests;
        this.quotations = quotations;
        this.vendors = vendors;
        this.approvals = approvals;
        this.settings = settings;
        this.calendar = calendar;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
        this.orders = orders;
    }

    /** A line as the maker sends it; {@code id} names a current line to keep, empty for a new line. */
    public record LineDetails(UUID id, String description, BigDecimal qty, String uom, long estRateMinor,
            String hsnSac) {}

    public record RequestDetails(
            String title,
            PurchaseRequestKind kind,
            PurchaseRequestPriority priority,
            LocalDate neededBy,
            String description,
            List<LineDetails> lines) {}

    public record RequestView(PurchaseRequest request, List<PurchaseRequestRevision> revisions) {}

    @Transactional
    public PurchaseRequest raise(UUID tenantId, UUID makerId, RequestDetails details) {
        tenantSql.setTenant(tenantId);
        List<PurchaseRequest.Line> lines = lines(details.lines(), List.of());
        PurchaseRequest request = new PurchaseRequest(UUID.randomUUID(), tenantId, requests.nextNumber(tenantId),
                details.title().strip(), details.kind(), details.priority(), details.neededBy(),
                blankToNull(details.description()), estimate(lines), PurchaseRequestStatus.DRAFT, 1, makerId, now(),
                null, null, null, 0, lines);
        requests.insert(request);
        return requests.find(request.id()).orElseThrow();
    }

    /**
     * Replaces a draft's header and lines. A line sent with the id of a current line keeps that id, so
     * quotations that price it still do; a current line left out is removed. A quotation that prices a
     * removed line, or one whose description, quantity or unit changed, then needs reconfirmation.
     */
    @Transactional
    public PurchaseRequest update(UUID tenantId, UUID requestId, long expectedVersion, RequestDetails details) {
        tenantSql.setTenant(tenantId);
        PurchaseRequest current = draftForUpdate(requestId, expectedVersion);
        List<PurchaseRequest.Line> lines = lines(details.lines(), current.lines());
        List<UUID> kept = lines.stream().map(PurchaseRequest.Line::id).toList();
        List<UUID> removed = current.lines().stream().map(PurchaseRequest.Line::id)
                .filter(id -> !kept.contains(id)).toList();
        requests.replaceDraft(new PurchaseRequest(current.id(), tenantId, current.number(), details.title().strip(),
                details.kind(), details.priority(), details.neededBy(), blankToNull(details.description()),
                estimate(lines), current.status(), current.revision(), current.createdBy(), current.createdAt(), null,
                null, null, current.version(), lines), removed, now());
        return requests.find(requestId).orElseThrow();
    }

    @Transactional(readOnly = true)
    public RequestView get(UUID tenantId, UUID requestId) {
        tenantSql.setTenant(tenantId);
        PurchaseRequest request = requests.find(requestId).orElseThrow(ProcurementException::notFound);
        return new RequestView(request, requests.revisions(requestId));
    }

    @Transactional(readOnly = true)
    public List<PurchaseRequest> page(UUID tenantId, PurchaseRequestStatus status, int page, int size) {
        tenantSql.setTenant(tenantId);
        return requests.page(status, page * size, size);
    }

    @Transactional(readOnly = true)
    public PurchaseRequestRevision revision(UUID tenantId, UUID requestId, int revision) {
        tenantSql.setTenant(tenantId);
        requests.find(requestId).orElseThrow(ProcurementException::notFound);
        return requests.revision(requestId, revision).orElseThrow(ProcurementException::revisionNotFound);
    }

    /**
     * Freezes the draft's terms and opens its approval round. Needs the society's minimum number of
     * quotations (not rejected, not waiting for reconfirmation, each with its document) and exactly one
     * selected quotation that is valid today, whose vendor is active and whose lines price only current
     * lines of the request.
     */
    @Transactional
    public PurchaseRequest submit(UUID tenantId, UUID submitterId, UUID requestId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        PurchaseRequest request = draftForUpdate(requestId, expectedVersion);
        List<Quotation> all = quotations.forRequest(requestId);
        if (all.stream().anyMatch(quotation -> quotation.status() == QuotationStatus.SELECTED
                && quotation.needsReconfirmation())) {
            throw ProcurementException.invalidTransition("The selected quotation prices request lines that were "
                    + "removed or changed; reconfirm it or update its lines before submission");
        }
        List<Quotation> counted = all.stream().filter(quotation -> quotation.status() != QuotationStatus.REJECTED
                && !quotation.needsReconfirmation()).toList();
        SocietySettings.Value setting = settings.current(tenantId, SettingKey.PROCUREMENT_MIN_QUOTATIONS);
        int minimum = setting.value().intValue();
        if (counted.size() < minimum) {
            throw ProcurementException.invalidTransition("The society needs at least " + minimum
                    + " quotations from different vendors that are not rejected or waiting for reconfirmation; "
                    + "this request has " + counted.size());
        }
        if (counted.stream().anyMatch(quotation -> quotation.documentId() == null)) {
            throw ProcurementException.invalidTransition(
                    "Every quotation that is not rejected needs its document attached before submission");
        }
        List<Quotation> selected = counted.stream().filter(quotation -> quotation.status() == QuotationStatus.SELECTED)
                .toList();
        if (selected.size() != 1) {
            throw ProcurementException.invalidTransition("Select exactly one quotation before submission");
        }
        Quotation chosen = selected.getFirst();
        List<UUID> currentLines = request.lines().stream().map(PurchaseRequest.Line::id).toList();
        if (chosen.lines().stream().anyMatch(line -> line.requestLineId() != null
                && !currentLines.contains(line.requestLineId()))) {
            throw ProcurementException.invalidTransition(
                    "The selected quotation prices a request line that no longer exists; update its lines");
        }
        Vendor vendor = vendors.find(chosen.vendorId()).orElseThrow(ProcurementException::vendorNotFound);
        if (!vendor.active()) {
            throw ProcurementException.invalidTransition("The selected quotation's vendor is inactive");
        }
        LocalDate today = calendar.today(tenantId);
        if (chosen.validUntil() != null && chosen.validUntil().isBefore(today)) {
            throw ProcurementException.invalidTransition("The selected quotation expired on " + chosen.validUntil());
        }
        ProcurementTerms.Frozen terms = ProcurementTerms.freeze(jsonMapper, request, all, chosen.id(), minimum,
                setting.version());
        ApprovalRound round = approvals.open(tenantId, SUBJECT_TYPE, requestId, terms.digest(), chosen.totalMinor(),
                submitterId);
        requests.insertRevision(tenantId, new PurchaseRequestRevision(UUID.randomUUID(), requestId, request.revision(),
                terms.json(), terms.digest(), chosen.totalMinor(), chosen.id(), counted.size(), minimum,
                setting.version(), submitterId, now(), round.id(), round.policyId(), round.policyVersion(),
                PurchaseRequestRevision.Outcome.PENDING, null, null, null));
        requests.updateStatus(requestId, PurchaseRequestStatus.DRAFT, PurchaseRequestStatus.SUBMITTED);
        PurchaseRequest submitted = requests.find(requestId).orElseThrow();
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PURCHASE_REQUEST_SUBMITTED,
                event(submitted, chosen.id(), chosen.totalMinor(), round.id())));
        return submitted;
    }

    /**
     * Cancels a request that is a draft, waiting for approval (its round is closed) or approved. An
     * approved request with a purchase order that is not cancelled cannot be cancelled.
     */
    @Transactional
    public PurchaseRequest cancel(UUID tenantId, UUID actorId, UUID requestId, long expectedVersion, String reason) {
        tenantSql.setTenant(tenantId);
        if (reason == null || reason.isBlank() || reason.strip().length() > 500) {
            throw ProcurementException.invalid("reason must contain between 1 and 500 characters");
        }
        PurchaseRequest request = requests.findForUpdate(requestId).orElseThrow(ProcurementException::notFound);
        if (request.status() == PurchaseRequestStatus.CANCELLED) {
            throw ProcurementException.invalidTransition("The purchase request is already cancelled");
        }
        requireVersion(request, expectedVersion);
        if (request.status() == PurchaseRequestStatus.APPROVED && orders.liveForRequest(requestId)) {
            throw ProcurementException.invalidTransition(
                    "The purchase request has a purchase order that is not cancelled; cancel the order first");
        }
        Instant now = now();
        if (request.status() == PurchaseRequestStatus.SUBMITTED) {
            PurchaseRequestRevision pending = requests.pendingRevision(requestId).orElseThrow();
            requests.decideRevision(pending.id(), PurchaseRequestRevision.Outcome.CANCELLED, actorId, now, null);
            approvals.close(tenantId, SUBJECT_TYPE, requestId);
        }
        requests.cancel(requestId, actorId, now, reason.strip());
        PurchaseRequest cancelled = requests.find(requestId).orElseThrow();
        outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PURCHASE_REQUEST_CANCELLED,
                event(cancelled, null, null, null)));
        return cancelled;
    }

    /**
     * A decision on the request's round from the approvals inbox. The person who raised or submitted the
     * request cannot decide, and the live terms must still be the ones the round was opened for.
     */
    @Transactional
    public void decide(UUID tenantId, ApprovalRound round, UUID deciderId, ApprovalDecisionType decision,
            String reason) {
        tenantSql.setTenant(tenantId);
        PurchaseRequest request = requests.findForUpdate(round.subjectId()).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Purchase request not found"));
        PurchaseRequestRevision pending = requests.pendingRevision(request.id()).orElse(null);
        if (request.status() != PurchaseRequestStatus.SUBMITTED || pending == null
                || !pending.approvalRoundId().equals(round.id())) {
            throw new ApprovalConflictException("The purchase request is not waiting for this approval round");
        }
        if (deciderId.equals(request.createdBy()) || deciderId.equals(pending.submittedBy())) {
            throw new ApprovalConflictException(
                    "The person who raised or submitted the purchase request cannot decide on it");
        }
        ProcurementTerms.Frozen live = ProcurementTerms.freeze(jsonMapper, request, quotations.forRequest(request.id()),
                pending.selectedQuotationId(), pending.minQuotations(), pending.minQuotationsSettingVersion());
        if (!live.digest().equals(round.subjectDigest()) || !live.digest().equals(pending.termsDigest())) {
            throw new ApprovalConflictException("The purchase request's terms no longer match the approval round");
        }
        ApprovalRound after = approvals.record(tenantId, round.id(), deciderId, decision, reason);
        if (after.status() == ApprovalRoundStatus.APPROVED) {
            requests.decideRevision(pending.id(), PurchaseRequestRevision.Outcome.APPROVED, deciderId, now(), null);
            requests.updateStatus(request.id(), PurchaseRequestStatus.SUBMITTED, PurchaseRequestStatus.APPROVED);
            outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PURCHASE_REQUEST_APPROVED,
                    event(requests.find(request.id()).orElseThrow(), pending.selectedQuotationId(),
                            pending.amountMinor(), round.id())));
        } else if (after.status() == ApprovalRoundStatus.REJECTED) {
            requests.decideRevision(pending.id(), PurchaseRequestRevision.Outcome.REJECTED, deciderId, now(),
                    reason.strip());
            requests.returnToDraft(request.id());
            outbox.append(new OutboxEvent(tenantId, TreasuryEventTypes.PURCHASE_REQUEST_RETURNED,
                    event(requests.find(request.id()).orElseThrow(), pending.selectedQuotationId(),
                            pending.amountMinor(), round.id())));
        }
    }

    // ---- shared with quotations ------------------------------------------------------------------------

    /** The request locked for a change to its terms: it must be a draft at the version the caller saw. */
    PurchaseRequest draftForUpdate(UUID requestId, Long expectedVersion) {
        PurchaseRequest request = requests.findForUpdate(requestId).orElseThrow(ProcurementException::notFound);
        if (request.status() != PurchaseRequestStatus.DRAFT) {
            throw ProcurementException.invalidTransition(
                    "The purchase request is " + request.status().name().toLowerCase() + "; only a draft changes");
        }
        if (expectedVersion != null) {
            requireVersion(request, expectedVersion);
        }
        return request;
    }

    private static void requireVersion(PurchaseRequest request, long expectedVersion) {
        if (request.version() != expectedVersion) {
            throw ProcurementException.staleVersion("purchase request", request.version());
        }
    }

    /** The new lines in order; an id must name one of the {@code current} lines, at most once. */
    private static List<PurchaseRequest.Line> lines(List<LineDetails> details, List<PurchaseRequest.Line> current) {
        if (details == null || details.isEmpty() || details.size() > MAX_LINES) {
            throw ProcurementException.invalid("A purchase request needs between 1 and " + MAX_LINES + " lines");
        }
        List<UUID> currentIds = current.stream().map(PurchaseRequest.Line::id).toList();
        List<PurchaseRequest.Line> lines = new ArrayList<>();
        for (int index = 0; index < details.size(); index++) {
            LineDetails line = Objects.requireNonNull(details.get(index));
            UUID id = line.id();
            if (id != null && !currentIds.contains(id)) {
                throw ProcurementException.invalid("Line " + (index + 1) + " names an id that is not a current line "
                        + "of the purchase request; leave id empty for a new line");
            }
            if (id != null && lines.stream().anyMatch(other -> other.id().equals(id))) {
                throw ProcurementException.invalid("Line id " + id + " appears more than once");
            }
            BigDecimal qty = quantity(line.qty());
            lines.add(new PurchaseRequest.Line(id != null ? id : UUID.randomUUID(), index + 1,
                    line.description().strip(), qty, line.uom().strip(), line.estRateMinor(),
                    PurchaseRequest.amount(qty, line.estRateMinor()), blankToNull(line.hsnSac())));
        }
        return lines;
    }

    /** A quantity above zero with at most three decimals and nine whole digits. */
    static BigDecimal quantity(BigDecimal qty) {
        if (qty == null || qty.signum() <= 0 || qty.stripTrailingZeros().scale() > 3
                || qty.setScale(3, java.math.RoundingMode.UNNECESSARY).precision() > 12) {
            throw ProcurementException.invalid("qty must be above zero with at most 9 whole digits and 3 decimals");
        }
        return qty.setScale(3, java.math.RoundingMode.UNNECESSARY);
    }

    private static long estimate(List<PurchaseRequest.Line> lines) {
        return lines.stream().mapToLong(PurchaseRequest.Line::estAmountMinor).reduce(0, Math::addExact);
    }

    static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private ObjectNode event(PurchaseRequest request, UUID quotationId, Long amountMinor, UUID roundId) {
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("requestId", request.id().toString())
                .put("number", request.number())
                .put("status", request.status().name())
                .put("revision", request.revision())
                .put("estimatedMinor", request.estimatedMinor());
        if (quotationId != null) {
            payload.put("selectedQuotationId", quotationId.toString());
            payload.put("amountMinor", amountMinor);
            payload.put("approvalRoundId", roundId.toString());
        }
        return payload;
    }
}
