package com.societix.treasury.internal;

import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.VendorContractRepository;
import com.societix.treasury.data.VendorRepository;
import com.societix.treasury.domain.RenewalType;
import com.societix.treasury.domain.TreasuryRecordException;
import com.societix.treasury.domain.TreasuryRecordNotFoundException;
import com.societix.treasury.domain.Vendor;
import com.societix.treasury.domain.VendorContract;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Vendor contracts (SOC-164). The society is the verified request society: {@link TenantSql} refuses
 * any other, and the recording member comes from the token's {@code userId} claim.
 */
@Service
public class VendorContractService {

    private final TenantSql tenantSql;
    private final VendorContractRepository contracts;
    private final VendorRepository vendors;
    private final MembershipAccess memberships;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public VendorContractService(
            TenantSql tenantSql,
            VendorContractRepository contracts,
            VendorRepository vendors,
            MembershipAccess memberships,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.contracts = contracts;
        this.vendors = vendors;
        this.memberships = memberships;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    /** What a new contract records; text is trimmed before it is stored. */
    public record NewContract(
            UUID vendorId,
            String scope,
            long contractValueMinor,
            LocalDate startsOn,
            LocalDate endsOn,
            RenewalType renewalType,
            Integer renewalNoticeDays,
            String documentReference) {}

    @Transactional
    public VendorContract create(UUID societyId, UUID userId, NewContract request) {
        tenantSql.setTenant(societyId);
        UUID membershipId = actor(societyId, userId);
        if (request.endsOn() != null && request.endsOn().isBefore(request.startsOn())) {
            throw TreasuryRecordException.invalid("The contract cannot end before it starts");
        }
        if ((request.renewalType() == RenewalType.NONE) != (request.renewalNoticeDays() == null)) {
            throw TreasuryRecordException.invalid(
                    "A renewal notice period is required for a renewing contract and not allowed otherwise");
        }
        if (request.renewalType() != RenewalType.NONE && request.endsOn() == null) {
            throw TreasuryRecordException.invalid("A renewing contract needs an end date");
        }
        Vendor vendor = vendors.find(request.vendorId())
                .orElseThrow(() -> TreasuryRecordException.invalid("The vendor does not exist"));
        if (!vendor.active()) {
            throw TreasuryRecordException.conflict("The vendor is inactive");
        }
        VendorContract contract = new VendorContract(
                UUID.randomUUID(),
                societyId,
                vendor.id(),
                vendor.displayName(),
                vendor.legalName(),
                request.scope().trim(),
                request.contractValueMinor(),
                request.startsOn(),
                request.endsOn(),
                request.renewalType(),
                request.renewalNoticeDays(),
                blankToNull(request.documentReference()),
                false,
                null,
                membershipId,
                Instant.now(),
                new VendorContract.PayoutLink(0, 0, 0),
                0);
        contracts.insert(contract);
        outbox.append(new OutboxEvent(societyId, "treasury.contract.recorded", jsonMapper.createObjectNode()
                .put("contractId", contract.id().toString())
                .put("vendorId", contract.vendorId().toString())
                .put("vendorReference", contract.vendorReference())));
        return get(societyId, contract.id());
    }

    @Transactional(readOnly = true)
    public VendorContract get(UUID societyId, UUID contractId) {
        tenantSql.setTenant(societyId);
        return contracts.find(contractId).orElseThrow(() -> new TreasuryRecordNotFoundException("Vendor contract was not found"));
    }

    @Transactional(readOnly = true)
    public List<VendorContract> page(UUID societyId, int page, int size) {
        tenantSql.setTenant(societyId);
        return contracts.page(page, size);
    }

    /** Ends a contract early. Terminating it again on the same date is a no-op. */
    @Transactional
    public VendorContract terminate(
            UUID societyId, UUID userId, UUID contractId, LocalDate terminatedOn, long expectedVersion) {
        tenantSql.setTenant(societyId);
        actor(societyId, userId);
        if (!contracts.lock(contractId)) {
            throw new TreasuryRecordNotFoundException("Vendor contract was not found");
        }
        VendorContract current = get(societyId, contractId);
        if (current.version() != expectedVersion) {
            throw TreasuryRecordException.staleVersion("vendor contract", current.version());
        }
        if (current.terminated()) {
            if (terminatedOn.equals(current.terminatedOn())) {
                return current;
            }
            throw TreasuryRecordException.conflict("The contract was already terminated on another date");
        }
        if (terminatedOn.isBefore(current.startsOn())) {
            throw TreasuryRecordException.invalid("The contract cannot be terminated before it starts");
        }
        contracts.terminate(contractId, terminatedOn);
        outbox.append(new OutboxEvent(societyId, "treasury.contract.terminated", jsonMapper.createObjectNode()
                .put("contractId", contractId.toString())
                .put("terminatedOn", terminatedOn.toString())));
        return get(societyId, contractId);
    }

    private UUID actor(UUID societyId, UUID userId) {
        return memberships.approvedMembershipOf(societyId, userId)
                .orElseThrow(() -> new AccessDeniedException("An approved society membership is required"));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
