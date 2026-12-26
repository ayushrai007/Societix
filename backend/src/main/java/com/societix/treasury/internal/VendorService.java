package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.data.VendorBankRevisionRepository;
import com.societix.treasury.data.VendorPayoutRepository;
import com.societix.treasury.data.VendorRepository;
import com.societix.treasury.domain.BankRevisionStatus;
import com.societix.treasury.domain.Vendor;
import com.societix.treasury.domain.VendorBankRevision;
import com.societix.treasury.domain.VendorException;
import com.societix.treasury.domain.VendorPayout;
import com.societix.treasury.domain.VendorStatus;
import com.societix.treasury.internal.VendorSecretProtector.Kind;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The society's vendor master (SOC-112, DNC-14) and the maker-checker flow for vendor bank accounts.
 *
 * <p>Every method runs in the request's verified society; {@link TenantSql#setTenant(UUID)} confirms
 * it and refuses any other society. Approving a new bank account sends every approved, not yet
 * submitted payout of that vendor back to {@code REQUESTED}, so a checker has to approve it again
 * against the new account.
 */
@Service
public class VendorService {

    private static final Pattern GSTIN = Pattern.compile("[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]");
    private static final Pattern PAN = Pattern.compile("[A-Z]{5}[0-9]{4}[A-Z]");
    private static final Pattern TDS_SECTION = Pattern.compile("[0-9]{3}[A-Z]{0,3}");
    private static final Pattern UDYAM = Pattern.compile("UDYAM-[A-Z]{2}-[0-9]{2}-[0-9]{7}");
    private static final Pattern CATEGORY = Pattern.compile("[A-Z][A-Z_]{0,39}");
    private static final Pattern ACCOUNT_NUMBER = Pattern.compile("[0-9]{9,18}");
    private static final Pattern IFSC = Pattern.compile("[A-Z]{4}0[A-Z0-9]{6}");

    private final TenantSql tenantSql;
    private final VendorRepository vendors;
    private final VendorBankRevisionRepository revisions;
    private final VendorPayoutRepository payouts;
    private final VendorSecretProtector protector;

    private final PayoutApprovals approvals;

    public VendorService(
            TenantSql tenantSql,
            VendorRepository vendors,
            VendorBankRevisionRepository revisions,
            VendorPayoutRepository payouts,
            VendorSecretProtector protector,
            PayoutApprovals approvals) {
        this.approvals = approvals;
        this.tenantSql = tenantSql;
        this.vendors = vendors;
        this.revisions = revisions;
        this.payouts = payouts;
        this.protector = protector;
    }

    /** Vendor fields as a caller sends them. On an update, a null field leaves the value unchanged. */
    public record VendorDetails(
            String legalName,
            String displayName,
            String gstin,
            String pan,
            String tdsSectionDefault,
            String msmeUdyam,
            String category,
            Long payableAccountId) {}

    /** One page of the vendor master in display-name order. */
    public record VendorPage(List<Vendor> items, int page, int size, long totalElements) {}

    /** An approved bank revision and the payouts that now need a new approval. */
    public record BankApproval(VendorBankRevision revision, List<UUID> reapprovalRequiredPayoutIds) {}

    @Transactional
    public Vendor create(UUID tenantId, UUID actorId, String idempotencyKey, VendorDetails details) {
        tenantSql.setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        Normalized fields = normalize(details, null);
        Optional<Vendor> existing = vendors.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            return matchingCreate(existing.get(), actorId, fields);
        }
        if (fields.gstin() != null && vendors.gstinUsedByAnother(fields.gstin(), null)) {
            throw VendorException.conflict("Another vendor already has this GSTIN");
        }
        Instant now = now();
        Vendor vendor = new Vendor(
                UUID.randomUUID(),
                tenantId,
                fields.legalName(),
                fields.displayName(),
                fields.gstin(),
                fields.pan() == null ? null : encrypt(Kind.PAN, fields.pan()),
                fields.tdsSectionDefault(),
                fields.msmeUdyam(),
                fields.category(),
                VendorStatus.ACTIVE,
                fields.payableAccountId(),
                0,
                actorId,
                key,
                now,
                now);
        if (!vendors.insert(vendor, createFingerprint(actorId, fields))) {
            Vendor concurrent = vendors.findByIdempotencyKey(key)
                    .orElseThrow(() -> VendorException.conflict("The vendor could not be created"));
            return matchingCreate(concurrent, actorId, fields);
        }
        return vendor;
    }

    @Transactional(readOnly = true)
    public VendorPage list(UUID tenantId, VendorStatus status, int page, int size) {
        tenantSql.setTenant(tenantId);
        if (page < 0 || size < 1 || size > 100) {
            throw VendorException.invalid("page must be 0 or more and size between 1 and 100");
        }
        return new VendorPage(vendors.page(status, page, size), page, size, vendors.count(status));
    }

    @Transactional(readOnly = true)
    public Vendor get(UUID tenantId, UUID vendorId) {
        tenantSql.setTenant(tenantId);
        return vendors.find(vendorId).orElseThrow(VendorException::vendorNotFound);
    }

    @Transactional
    public Vendor update(UUID tenantId, UUID vendorId, long expectedVersion, VendorDetails changes) {
        tenantSql.setTenant(tenantId);
        Vendor current = vendors.findForUpdate(vendorId).orElseThrow(VendorException::vendorNotFound);
        if (current.version() != expectedVersion) {
            throw VendorException.staleVersion(current.version());
        }
        Normalized fields = normalize(changes, current);
        if (fields.gstin() != null
                && !fields.gstin().equals(current.gstin())
                && vendors.gstinUsedByAnother(fields.gstin(), vendorId)) {
            throw VendorException.conflict("Another vendor already has this GSTIN");
        }
        Vendor updated = new Vendor(
                current.id(),
                current.tenantId(),
                fields.legalName(),
                fields.displayName(),
                fields.gstin(),
                changes.pan() == null ? current.panEncrypted() : encrypt(Kind.PAN, fields.pan()),
                fields.tdsSectionDefault(),
                fields.msmeUdyam(),
                fields.category(),
                current.status(),
                fields.payableAccountId(),
                current.version() + 1,
                current.createdBy(),
                current.idempotencyKey(),
                current.createdAt(),
                now());
        if (!vendors.update(updated, expectedVersion)) {
            throw VendorException.staleVersion(current.version());
        }
        return updated;
    }

    /** Stops new payouts to the vendor. Repeating it on an inactive vendor changes nothing. */
    @Transactional
    public Vendor deactivate(UUID tenantId, UUID vendorId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        Vendor current = vendors.findForUpdate(vendorId).orElseThrow(VendorException::vendorNotFound);
        if (current.status() == VendorStatus.INACTIVE) {
            return current;
        }
        if (current.version() != expectedVersion) {
            throw VendorException.staleVersion(current.version());
        }
        Vendor inactive = new Vendor(
                current.id(),
                current.tenantId(),
                current.legalName(),
                current.displayName(),
                current.gstin(),
                current.panEncrypted(),
                current.tdsSectionDefault(),
                current.msmeUdyam(),
                current.category(),
                VendorStatus.INACTIVE,
                current.payableAccountId(),
                current.version() + 1,
                current.createdBy(),
                current.idempotencyKey(),
                current.createdAt(),
                now());
        if (!vendors.update(inactive, expectedVersion)) {
            throw VendorException.staleVersion(current.version());
        }
        return inactive;
    }

    @Transactional
    public VendorBankRevision proposeBankRevision(
            UUID tenantId,
            UUID actorId,
            UUID vendorId,
            String idempotencyKey,
            String accountNumber,
            String ifsc,
            String beneficiaryName) {
        tenantSql.setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        String account = required(accountNumber, "accountNumber").replace(" ", "");
        String code = required(ifsc, "ifsc").toUpperCase(Locale.ROOT);
        String beneficiary = required(beneficiaryName, "beneficiaryName");
        if (!ACCOUNT_NUMBER.matcher(account).matches()) {
            throw VendorException.invalid("accountNumber must have 9 to 18 digits");
        }
        if (!IFSC.matcher(code).matches()) {
            throw VendorException.invalid("ifsc must be an 11-character IFSC such as HDFC0001234");
        }
        if (beneficiary.length() > 140) {
            throw VendorException.invalid("beneficiaryName must have at most 140 characters");
        }
        Optional<VendorBankRevision> existing = revisions.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            return matchingProposal(existing.get(), actorId, vendorId, account, code, beneficiary);
        }
        vendors.find(vendorId).orElseThrow(VendorException::vendorNotFound);
        VendorBankRevision revision = new VendorBankRevision(
                UUID.randomUUID(),
                tenantId,
                vendorId,
                account.substring(account.length() - 4),
                encrypt(Kind.BANK_ACCOUNT, account),
                code,
                beneficiary,
                BankRevisionStatus.PROPOSED,
                actorId,
                now(),
                null,
                null,
                null,
                null,
                key,
                0);
        if (!revisions.insert(revision)) {
            VendorBankRevision concurrent = revisions.findByIdempotencyKey(key)
                    .orElseThrow(() -> VendorException.conflict("The bank account could not be proposed"));
            return matchingProposal(concurrent, actorId, vendorId, account, code, beneficiary);
        }
        return revision;
    }

    /**
     * Approves a proposed bank account. The approver must differ from the proposer. The previous
     * account stops being current, and approved payouts of the vendor go back to {@code REQUESTED}.
     * Repeating the approval as the same approver returns the approved revision.
     */
    @Transactional
    public BankApproval approveBankRevision(
            UUID tenantId, UUID approverId, UUID vendorId, UUID revisionId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        vendors.findForUpdate(vendorId).orElseThrow(VendorException::vendorNotFound);
        VendorBankRevision revision = revisions.find(vendorId, revisionId)
                .orElseThrow(VendorException::revisionNotFound);
        if (revision.version() != expectedVersion) {
            throw VendorException.staleVersion("bank revision", revision.version());
        }
        if (revision.status() == BankRevisionStatus.APPROVED) {
            if (approverId.equals(revision.approvedBy())) {
                return new BankApproval(revision, List.of());
            }
            throw VendorException.invalidTransition("The bank account was already approved by another user");
        }
        if (approverId.equals(revision.proposedBy())) {
            throw VendorException.makerChecker();
        }
        Optional<VendorBankRevision> current = revisions.findCurrent(vendorId);
        if (current.isPresent() && current.get().approvedAt().isAfter(revision.proposedAt())) {
            throw VendorException.invalidTransition(
                    "A newer bank account was approved after this one was proposed; propose it again");
        }
        Instant approvedAt = now();
        if (current.isPresent() && !approvedAt.isAfter(current.get().approvedAt())) {
            approvedAt = current.get().approvedAt().plus(1, ChronoUnit.MICROS);
        }
        Instant at = approvedAt;
        current.ifPresent(previous -> revisions.close(previous, at));
        revisions.approve(revision, approverId, at);
        List<VendorPayout> revoked = payouts.revokeApprovals(vendorId);
        for (VendorPayout payout : revoked) {
            payouts.appendAction(payout, "APPROVAL_REVOKED", approverId, "bank-revision:" + revisionId, at);
        }
        // SOC-114: approval rounds are pinned to the bank account. Every requested payout of the vendor,
        // revoked just now or still collecting approvals, gets a round for the new account, and the
        // approvals given for the old one stop counting.
        for (VendorPayout payout : payouts.requestedForVendor(vendorId)) {
            approvals.open(payout);
        }
        VendorBankRevision approved = revisions.find(vendorId, revisionId)
                .orElseThrow(VendorException::revisionNotFound);
        return new BankApproval(approved, revoked.stream().map(VendorPayout::id).toList());
    }

    @Transactional(readOnly = true)
    public List<VendorBankRevision> bankRevisions(UUID tenantId, UUID vendorId) {
        tenantSql.setTenant(tenantId);
        vendors.find(vendorId).orElseThrow(VendorException::vendorNotFound);
        return revisions.forVendor(vendorId);
    }

    /** One bank-account revision of the vendor; another society's or another vendor's is not found. */
    @Transactional(readOnly = true)
    public VendorBankRevision bankRevision(UUID tenantId, UUID vendorId, UUID revisionId) {
        tenantSql.setTenant(tenantId);
        vendors.find(vendorId).orElseThrow(VendorException::vendorNotFound);
        return revisions.find(vendorId, revisionId).orElseThrow(VendorException::revisionNotFound);
    }

    /**
     * A replay matches the create request as it was first sent, not the vendor as it is now, so a
     * retry after a later edit still gets the created vendor back (SOC-50 idempotency).
     */
    private Vendor matchingCreate(Vendor existing, UUID actorId, Normalized fields) {
        // A vendor written without a recorded request (test data, or a row from before it was kept) is
        // matched against its current fields instead.
        VendorRepository.CreateRequest original = vendors.createRequest(existing.id())
                .orElseGet(() -> new VendorRepository.CreateRequest(
                        createFingerprint(existing.createdBy(), new Normalized(
                                existing.legalName(), existing.displayName(), existing.gstin(), null,
                                existing.tdsSectionDefault(), existing.msmeUdyam(), existing.category(),
                                existing.payableAccountId())),
                        existing.panEncrypted()));
        boolean same = original.sha256().equals(createFingerprint(actorId, fields))
                && Objects.equals(
                        original.panEncrypted() == null ? null : protector.decrypt(Kind.PAN, original.panEncrypted()),
                        fields.pan());
        if (!same) {
            throw VendorException.idempotencyConflict();
        }
        return existing;
    }

    private VendorBankRevision matchingProposal(
            VendorBankRevision existing,
            UUID actorId,
            UUID vendorId,
            String account,
            String ifsc,
            String beneficiary) {
        boolean same = actorId.equals(existing.proposedBy())
                && vendorId.equals(existing.vendorId())
                && ifsc.equals(existing.ifsc())
                && beneficiary.equals(existing.beneficiaryName())
                && account.equals(protector.decrypt(Kind.BANK_ACCOUNT, existing.accountEncrypted()));
        if (!same) {
            throw VendorException.idempotencyConflict();
        }
        return existing;
    }

    /** SHA-256 of who sent a create and its fields other than the PAN, which is kept encrypted instead. */
    private static String createFingerprint(UUID actorId, Normalized fields) {
        StringBuilder canonical = new StringBuilder("vendor-create.v1");
        for (Object part : new Object[] {
                actorId, fields.legalName(), fields.displayName(), fields.gstin(), fields.tdsSectionDefault(),
                fields.msmeUdyam(), fields.category(), fields.payableAccountId()}) {
            canonical.append('\u001f').append(part == null ? "\u0000" : part.toString());
        }
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record Normalized(
            String legalName,
            String displayName,
            String gstin,
            String pan,
            String tdsSectionDefault,
            String msmeUdyam,
            String category,
            Long payableAccountId) {}

    /** Validates and normalizes fields. With a current vendor, null fields keep its values. */
    private Normalized normalize(VendorDetails details, Vendor current) {
        String legalName = pick(trim(details.legalName()), current == null ? null : current.legalName());
        if (legalName == null) {
            throw VendorException.invalid("legalName is required");
        }
        if (legalName.length() > 200) {
            throw VendorException.invalid("legalName must have at most 200 characters");
        }
        String displayName = pick(trim(details.displayName()), current == null ? legalName : current.displayName());
        if (displayName.length() > 120) {
            throw VendorException.invalid("displayName must have at most 120 characters");
        }
        String gstin = pick(upper(details.gstin()), current == null ? null : current.gstin());
        if (gstin != null && !GSTIN.matcher(gstin).matches()) {
            throw VendorException.invalid("gstin must be a 15-character GSTIN");
        }
        String pan = upper(details.pan());
        if (pan != null && !PAN.matcher(pan).matches()) {
            throw VendorException.invalid("pan must be a 10-character PAN such as ABCDE1234F");
        }
        String tds = pick(upper(details.tdsSectionDefault()), current == null ? null : current.tdsSectionDefault());
        if (tds != null && !TDS_SECTION.matcher(tds).matches()) {
            throw VendorException.invalid("tdsSectionDefault must be an Income-tax section such as 194C");
        }
        String udyam = pick(upper(details.msmeUdyam()), current == null ? null : current.msmeUdyam());
        if (udyam != null && !UDYAM.matcher(udyam).matches()) {
            throw VendorException.invalid("msmeUdyam must be an Udyam registration number such as UDYAM-MH-01-0000001");
        }
        String category = pick(upper(details.category()), current == null ? null : current.category());
        if (category == null || !CATEGORY.matcher(category).matches()) {
            throw VendorException.invalid("category is required and uses capital letters and underscores, such as HOUSEKEEPING");
        }
        Long payable = details.payableAccountId() != null
                ? details.payableAccountId()
                : current == null ? null : current.payableAccountId();
        if (details.payableAccountId() != null && !vendors.isPayableAccount(details.payableAccountId())) {
            throw VendorException.invalid("payableAccountId must be an active liability account of this society");
        }
        return new Normalized(legalName, displayName, gstin, pan, tds, udyam, category, payable);
    }

    private byte[] encrypt(Kind kind, String value) {
        if (!protector.isConfigured()) {
            throw VendorException.unavailable();
        }
        return protector.encrypt(kind, value);
    }

    private static String required(String value, String field) {
        String trimmed = trim(value);
        if (trimmed == null) {
            throw VendorException.invalid(field + " is required");
        }
        return trimmed;
    }

    private static String pick(String value, String fallback) {
        return value != null ? value : fallback;
    }

    private static String trim(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String upper(String value) {
        String trimmed = trim(value);
        return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
    }

    private static String idempotencyKey(String value) {
        if (value == null || value.isBlank() || value.length() > 200) {
            throw VendorException.invalid("Idempotency-Key must contain between 1 and 200 characters");
        }
        return value.trim();
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
