package com.societix.governance.internal;

import com.societix.governance.data.CommitteeHandoverRepository;
import com.societix.governance.data.CommitteeTermRepository;
import com.societix.governance.domain.CommitteeHandover;
import com.societix.governance.domain.CommitteeTerm;
import com.societix.governance.domain.CommitteeTermStatus;
import com.societix.governance.domain.GovernanceException;
import com.societix.governance.domain.HandoverPack;
import com.societix.governance.domain.HandoverStatus;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.access.CommitteeAccessTransfer;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.access.MembershipAccessException;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.handover.TreasuryHandoverException;
import com.societix.treasury.handover.TreasuryHandoverRecords;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Committee handover (SOC-164): the outgoing committee proposes the incoming one, generates the
 * handover pack, and transfers access; the incoming committee reads and acknowledges the pack.
 *
 * <p>The transfer is one transaction: committee roles are revoked from every member outside the
 * incoming committee and granted to the incoming members (each change bumps the member's
 * authorization version, so old tokens stop working at once), the planned bank signatories are
 * installed, the outgoing term ends and the incoming term starts. Each role change is recorded in
 * {@code committee_access_change}, the transfer appends a {@code COMMITTEE_ACCESS_TRANSFERRED}
 * entry (operation id: the handover id) to the tamper-evident audit log (SOC-40), and the handover
 * writes {@code governance.committee.handover.*} outbox events, all in the same transaction.
 */
@Service
public class CommitteeHandoverService {

    private final TenantSql tenantSql;
    private final CommitteeHandoverRepository handovers;
    private final CommitteeTermRepository terms;
    private final CommitteeTermService termService;
    private final MembershipAccess memberships;
    private final TreasuryHandoverRecords treasury;
    private final HandoverPackAssembler assembler;
    private final GovernanceActor actor;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final AuditLog auditLog;

    public CommitteeHandoverService(
            TenantSql tenantSql,
            CommitteeHandoverRepository handovers,
            CommitteeTermRepository terms,
            CommitteeTermService termService,
            MembershipAccess memberships,
            TreasuryHandoverRecords treasury,
            HandoverPackAssembler assembler,
            GovernanceActor actor,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            AuditLog auditLog) {
        this.auditLog = auditLog;
        this.tenantSql = tenantSql;
        this.handovers = handovers;
        this.terms = terms;
        this.termService = termService;
        this.memberships = memberships;
        this.treasury = treasury;
        this.assembler = assembler;
        this.actor = actor;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    /** A handover with both of its committee terms. */
    public record HandoverView(CommitteeHandover handover, CommitteeTerm outgoing, CommitteeTerm incoming) {}

    /**
     * Starts a handover from the sitting committee to the elected incoming committee. Only a secretary
     * of the sitting committee may start it, and a society has at most one handover in DRAFT.
     */
    @Transactional
    public HandoverView create(
            UUID societyId,
            UUID userId,
            LocalDate electedOn,
            List<CommitteeTerm.Seat> incomingSeats,
            List<CommitteeHandover.SignatoryPlan> signatoryPlan) {
        tenantSql.setTenant(societyId);
        UUID creator = actor.membership(societyId, userId);
        CommitteeTerm outgoing = terms.active()
                .orElseThrow(() -> GovernanceException.conflict("Record the sitting committee before starting a handover"));
        if (!outgoing.seats(creator, Role.SECRETARY)) {
            throw GovernanceException.forbidden("Only a secretary of the sitting committee can start a handover");
        }
        if (electedOn.isAfter(LocalDate.now(ZoneOffset.UTC))) {
            throw GovernanceException.invalid("The incoming committee cannot be elected in the future");
        }
        termService.validSeats(societyId, incomingSeats);
        List<CommitteeHandover.SignatoryPlan> plan = validPlan(societyId, signatoryPlan);
        if (handovers.draftExists()) {
            throw GovernanceException.conflict("The society already has a handover in progress");
        }

        Instant now = Instant.now();
        requireNoLaterSignatoryChanges(societyId, plan, LocalDate.ofInstant(now, ZoneOffset.UTC));
        CommitteeTerm incoming = new CommitteeTerm(
                UUID.randomUUID(), CommitteeTermStatus.PROPOSED, electedOn, null, null, creator, now, incomingSeats);
        if (!terms.insert(societyId, incoming)) {
            throw GovernanceException.conflict("The society already has a handover in progress");
        }
        CommitteeHandover handover = new CommitteeHandover(
                UUID.randomUUID(),
                outgoing.id(),
                incoming.id(),
                HandoverStatus.DRAFT,
                creator,
                now,
                null,
                null,
                null,
                null,
                null,
                plan,
                List.of(),
                List.of());
        if (!handovers.insert(societyId, handover)) {
            throw GovernanceException.conflict("The society already has a handover in progress");
        }
        event(societyId, "governance.committee.handover.created", handover.id(), HandoverStatus.DRAFT);
        return view(societyId, handover.id());
    }

    @Transactional(readOnly = true)
    public HandoverView get(UUID societyId, UUID handoverId) {
        tenantSql.setTenant(societyId);
        return view(societyId, handoverId);
    }

    @Transactional(readOnly = true)
    public List<HandoverView> page(UUID societyId, int page, int size) {
        tenantSql.setTenant(societyId);
        return handovers.page(page, size).stream()
                .map(handover -> new HandoverView(
                        handover, term(handover.outgoingTermId()), term(handover.incomingTermId())))
                .toList();
    }

    /**
     * Generates the next pack version from the society's current records. Any member of the outgoing
     * committee may generate it while the handover is in DRAFT.
     *
     * <p>The pack is read from one database snapshot (repeatable read), so its balances, contracts,
     * signatories, tickets and payouts all describe the same moment. A generation that overlaps another
     * one for the same handover cannot see the other's version, so it fails with 409 and nothing is stored.
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public HandoverPack generatePack(UUID societyId, UUID userId, UUID handoverId) {
        tenantSql.setTenant(societyId);
        UUID generator = actor.membership(societyId, userId);
        CommitteeHandover handover;
        try {
            handover = lockedHandover(handoverId);
        } catch (ConcurrencyFailureException concurrent) {
            throw concurrentGeneration();
        }
        CommitteeTerm outgoing = term(handover.outgoingTermId());
        if (!outgoing.seats(generator)) {
            throw GovernanceException.forbidden("Only the outgoing committee can generate the handover pack");
        }
        if (handover.status() != HandoverStatus.DRAFT) {
            throw GovernanceException.conflict("The pack can only be generated before access is transferred");
        }
        Instant now = Instant.now();
        requireNoLaterSignatoryChanges(
                societyId, handover.signatoryPlan(), LocalDate.ofInstant(now, ZoneOffset.UTC));
        int version = handovers.latestPack(handoverId).map(HandoverPack::version).orElse(0) + 1;
        HandoverPack pack;
        try {
            pack = handovers.insertPack(
                    societyId,
                    handoverId,
                    version,
                    generator,
                    now,
                    assembler.assemble(
                            societyId, handover, outgoing, term(handover.incomingTermId()), version, generator, now));
        } catch (DuplicateKeyException | ConcurrencyFailureException concurrent) {
            throw concurrentGeneration();
        }
        ObjectNode payload = payload(handoverId, HandoverStatus.DRAFT)
                .put("packVersion", pack.version())
                .put("contentSha256", pack.contentSha256());
        outbox.append(new OutboxEvent(societyId, "governance.committee.handover.pack-generated", payload));
        return pack;
    }

    /**
     * Reads a pack version, or the latest when {@code version} is null. The incoming committee can
     * always read it; the outgoing committee only until access is transferred; auditors always.
     */
    @Transactional(readOnly = true)
    public HandoverPack readPack(UUID societyId, UUID userId, UUID handoverId, Integer version, boolean auditor) {
        tenantSql.setTenant(societyId);
        requirePackReader(societyId, userId, handoverId, auditor);
        return (version == null ? handovers.latestPack(handoverId) : handovers.pack(handoverId, version))
                .orElseThrow(() -> GovernanceException.notFound("Handover pack was not found"));
    }

    @Transactional(readOnly = true)
    public List<HandoverPack> packVersions(UUID societyId, UUID userId, UUID handoverId, boolean auditor) {
        tenantSql.setTenant(societyId);
        requirePackReader(societyId, userId, handoverId, auditor);
        return handovers.packVersions(handoverId);
    }

    /**
     * Transfers committee access to the incoming committee. Only a secretary of the outgoing committee
     * can transfer, only after a pack exists, and {@code packVersion} must name the latest version so
     * the committee hands over the pack it reviewed.
     */
    @Transactional
    public HandoverView transfer(UUID societyId, UUID userId, UUID handoverId, int packVersion) {
        tenantSql.setTenant(societyId);
        UUID transferrer = actor.membership(societyId, userId);
        CommitteeHandover handover = lockedHandover(handoverId);
        CommitteeTerm outgoing = term(handover.outgoingTermId());
        CommitteeTerm incoming = term(handover.incomingTermId());
        if (handover.status() == HandoverStatus.TRANSFERRED || handover.status() == HandoverStatus.ACKNOWLEDGED) {
            // A retry after a lost response. The transfer changed the caller's roles, so it is checked by
            // seat on either committee or by who transferred, not by the caller's current role.
            if (!transferrer.equals(handover.transferredByMembershipId())
                    && !outgoing.seats(transferrer) && !incoming.seats(transferrer)) {
                throw GovernanceException.forbidden("Only a member of the outgoing or incoming committee can confirm a transfer");
            }
            if (packVersion == handover.transferredPackVersion()) {
                return view(societyId, handoverId);
            }
            throw GovernanceException.conflict("The handover was already transferred with another pack version");
        }
        if (!outgoing.seats(transferrer, Role.SECRETARY)) {
            throw GovernanceException.forbidden("Only a secretary of the outgoing committee can transfer access");
        }
        if (handover.status() != HandoverStatus.DRAFT) {
            throw GovernanceException.conflict("A cancelled handover cannot be transferred");
        }
        int latest = handovers.latestPack(handoverId)
                .map(HandoverPack::version)
                .orElseThrow(() -> GovernanceException.conflict("Generate the handover pack before transferring access"));
        if (packVersion != latest) {
            throw GovernanceException.conflict("Pack version " + latest + " is the latest; review it before transferring");
        }

        Instant now = Instant.now();
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        requireNoLaterSignatoryChanges(societyId, handover.signatoryPlan(), today);
        CommitteeAccessTransfer transfer;
        try {
            transfer = memberships.transferCommitteeAccess(societyId, incoming.rolesByMember());
        } catch (MembershipAccessException exception) {
            throw GovernanceException.conflict(
                    "Access cannot move to the incoming committee: " + exception.getMessage());
        }
        for (CommitteeAccessTransfer.RoleChange change : transfer.changes()) {
            handovers.insertAccessChange(
                    societyId,
                    handoverId,
                    new CommitteeHandover.AccessChange(
                            change.membershipId(), change.rolesBefore(), change.rolesAfter(), now));
        }
        for (CommitteeHandover.SignatoryPlan plan : handover.signatoryPlan()) {
            try {
                treasury.replaceSignatories(
                        societyId,
                        plan.bankAccountId(),
                        plan.signatoryMembershipIds(),
                        today,
                        "committee-handover:" + handoverId);
            } catch (TreasuryHandoverException exception) {
                throw GovernanceException.conflict(
                        "Bank signatories cannot move to the incoming committee: " + exception.getMessage());
            }
        }
        if (terms.end(outgoing.id(), today) != 1 || terms.activate(incoming.id(), today) != 1) {
            throw GovernanceException.conflict("The committee terms changed during the handover");
        }
        if (handovers.markTransferred(handoverId, transferrer, now, packVersion) != 1) {
            throw GovernanceException.conflict("The handover changed during the transfer");
        }
        auditLog.append(societyId, AuditLog.Action.COMMITTEE_ACCESS_TRANSFERRED, handoverId);
        ObjectNode payload = payload(handoverId, HandoverStatus.TRANSFERRED)
                .put("packVersion", packVersion)
                .put("outgoingTermId", outgoing.id().toString())
                .put("incomingTermId", incoming.id().toString());
        ArrayNode changed = payload.putArray("changedMembershipIds");
        transfer.changes().forEach(change -> changed.add(change.membershipId().toString()));
        ArrayNode accounts = payload.putArray("signatoryChangedBankAccountIds");
        handover.signatoryPlan().forEach(plan -> accounts.add(plan.bankAccountId().toString()));
        outbox.append(new OutboxEvent(societyId, "governance.committee.handover.transferred", payload));
        return view(societyId, handoverId);
    }

    /** Abandons a DRAFT handover; its incoming term is withdrawn and nothing else changes. */
    @Transactional
    public HandoverView cancel(UUID societyId, UUID userId, UUID handoverId) {
        tenantSql.setTenant(societyId);
        UUID canceller = actor.membership(societyId, userId);
        CommitteeHandover handover = lockedHandover(handoverId);
        if (!term(handover.outgoingTermId()).seats(canceller, Role.SECRETARY)) {
            throw GovernanceException.forbidden("Only a secretary of the outgoing committee can cancel the handover");
        }
        if (handover.status() == HandoverStatus.CANCELLED) {
            return view(societyId, handoverId);
        }
        if (handover.status() != HandoverStatus.DRAFT) {
            throw GovernanceException.conflict("A transferred handover cannot be cancelled");
        }
        Instant now = Instant.now();
        if (handovers.markCancelled(handoverId, canceller, now) != 1 || terms.withdraw(handover.incomingTermId()) != 1) {
            throw GovernanceException.conflict("The handover changed during cancellation");
        }
        event(societyId, "governance.committee.handover.cancelled", handoverId, HandoverStatus.CANCELLED);
        return view(societyId, handoverId);
    }

    /**
     * Records that an incoming committee member received the transferred pack. Acknowledging twice
     * is a no-op; the first acknowledgement moves the handover to ACKNOWLEDGED.
     */
    @Transactional
    public HandoverView acknowledge(UUID societyId, UUID userId, UUID handoverId) {
        tenantSql.setTenant(societyId);
        UUID member = actor.membership(societyId, userId);
        CommitteeHandover handover = lockedHandover(handoverId);
        if (!term(handover.incomingTermId()).seats(member)) {
            throw GovernanceException.forbidden("Only the incoming committee can acknowledge the handover");
        }
        if (handover.status() != HandoverStatus.TRANSFERRED && handover.status() != HandoverStatus.ACKNOWLEDGED) {
            throw GovernanceException.conflict("The handover can only be acknowledged after access is transferred");
        }
        Instant now = Instant.now();
        boolean recorded = handovers.insertAcknowledgement(
                societyId,
                handoverId,
                new CommitteeHandover.Acknowledgement(member, handover.transferredPackVersion(), now));
        if (recorded) {
            handovers.markAcknowledged(handoverId);
            outbox.append(new OutboxEvent(
                    societyId,
                    "governance.committee.handover.acknowledged",
                    payload(handoverId, HandoverStatus.ACKNOWLEDGED)
                            .put("membershipId", member.toString())
                            .put("packVersion", handover.transferredPackVersion())));
        }
        return view(societyId, handoverId);
    }

    private void requirePackReader(UUID societyId, UUID userId, UUID handoverId, boolean auditor) {
        UUID reader = actor.membership(societyId, userId);
        CommitteeHandover handover = handovers.find(handoverId)
                .orElseThrow(() -> GovernanceException.notFound("Committee handover was not found"));
        if (auditor) {
            return;
        }
        // A cancelled handover withdrew its incoming term, so the people named on it lose access to the pack.
        if (handover.status() != HandoverStatus.CANCELLED && term(handover.incomingTermId()).seats(reader)) {
            return;
        }
        // The outgoing committee keeps access while it is still in office: before the transfer, or after a cancel.
        if ((handover.status() == HandoverStatus.DRAFT || handover.status() == HandoverStatus.CANCELLED)
                && term(handover.outgoingTermId()).seats(reader)) {
            return;
        }
        throw GovernanceException.forbidden("Only the incoming committee can read this handover pack");
    }

    private List<CommitteeHandover.SignatoryPlan> validPlan(UUID societyId, List<CommitteeHandover.SignatoryPlan> plan) {
        if (plan == null || plan.isEmpty()) {
            return List.of();
        }
        Set<UUID> accounts = new HashSet<>();
        Set<UUID> members = new HashSet<>();
        for (CommitteeHandover.SignatoryPlan entry : plan) {
            if (!accounts.add(entry.bankAccountId())) {
                throw GovernanceException.invalid("A bank account appears twice in the signatory plan");
            }
            if (entry.signatoryMembershipIds().isEmpty() || entry.signatoryMembershipIds().size() > 10) {
                throw GovernanceException.invalid("Each bank account needs between 1 and 10 signatories");
            }
            members.addAll(entry.signatoryMembershipIds());
        }
        try {
            treasury.requireBankAccounts(societyId, accounts);
        } catch (TreasuryHandoverException exception) {
            throw GovernanceException.invalid("Every planned bank account must belong to this society");
        }
        try {
            memberships.requireApprovedResidents(societyId, members);
        } catch (MembershipAccessException exception) {
            throw GovernanceException.invalid("Every planned signatory must be an approved resident member of this society");
        }
        return List.copyOf(plan);
    }

    private void requireNoLaterSignatoryChanges(
            UUID societyId, List<CommitteeHandover.SignatoryPlan> plan, LocalDate date) {
        try {
            treasury.requireNoSignatoryChangesAfter(
                    societyId,
                    plan.stream().map(CommitteeHandover.SignatoryPlan::bankAccountId).toList(),
                    date);
        } catch (TreasuryHandoverException exception) {
            throw GovernanceException.conflict(
                    "Bank signatories cannot move to the incoming committee: " + exception.getMessage());
        }
    }

    private static GovernanceException concurrentGeneration() {
        return GovernanceException.conflict("Another pack was generated at the same time; generate it again");
    }

    private CommitteeHandover lockedHandover(UUID handoverId) {
        return handovers.findForUpdate(handoverId)
                .orElseThrow(() -> GovernanceException.notFound("Committee handover was not found"));
    }

    private HandoverView view(UUID societyId, UUID handoverId) {
        CommitteeHandover handover = handovers.find(handoverId)
                .orElseThrow(() -> GovernanceException.notFound("Committee handover was not found"));
        return new HandoverView(handover, term(handover.outgoingTermId()), term(handover.incomingTermId()));
    }

    private CommitteeTerm term(UUID termId) {
        return terms.find(termId).orElseThrow(() -> new IllegalStateException("Handover committee term is missing"));
    }

    private void event(UUID societyId, String type, UUID handoverId, HandoverStatus status) {
        outbox.append(new OutboxEvent(societyId, type, payload(handoverId, status)));
    }

    private ObjectNode payload(UUID handoverId, HandoverStatus status) {
        return jsonMapper.createObjectNode().put("handoverId", handoverId.toString()).put("status", status.name());
    }
}
