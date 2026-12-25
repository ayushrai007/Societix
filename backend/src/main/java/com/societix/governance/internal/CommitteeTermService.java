package com.societix.governance.internal;

import com.societix.governance.data.CommitteeTermRepository;
import com.societix.governance.domain.CommitteeTerm;
import com.societix.governance.domain.CommitteeTermStatus;
import com.societix.governance.domain.GovernanceException;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.access.MembershipAccessException;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Committee terms (SOC-164). A society records its sitting committee once; after that, terms change
 * only through a committee handover.
 */
@Service
public class CommitteeTermService {

    private final TenantSql tenantSql;
    private final CommitteeTermRepository terms;
    private final MembershipAccess memberships;
    private final GovernanceActor actor;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public CommitteeTermService(
            TenantSql tenantSql,
            CommitteeTermRepository terms,
            MembershipAccess memberships,
            GovernanceActor actor,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.terms = terms;
        this.memberships = memberships;
        this.actor = actor;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    /**
     * Records the society's sitting committee as its ACTIVE term. The seats must match exactly the
     * committee roles members hold today, so the record never disagrees with who has access.
     */
    @Transactional
    public CommitteeTerm recordSitting(
            UUID societyId, UUID userId, LocalDate electedOn, LocalDate startsOn, List<CommitteeTerm.Seat> seats) {
        tenantSql.setTenant(societyId);
        UUID recorder = actor.membership(societyId, userId);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        if (startsOn.isAfter(today)) {
            throw GovernanceException.invalid("The sitting committee's start date cannot be in the future");
        }
        if (electedOn != null && electedOn.isAfter(startsOn)) {
            throw GovernanceException.invalid("The committee cannot start before it was elected");
        }
        Map<UUID, Set<Role>> seatRoles = validSeats(societyId, seats);
        if (terms.active().isPresent()) {
            throw GovernanceException.conflict("The society already has a sitting committee term");
        }
        if (!seatRoles.equals(memberships.currentCommitteeRoles(societyId))) {
            throw GovernanceException.conflict(
                    "The seats must match the committee roles members currently hold");
        }
        CommitteeTerm term = new CommitteeTerm(
                UUID.randomUUID(),
                CommitteeTermStatus.ACTIVE,
                electedOn,
                startsOn,
                null,
                recorder,
                Instant.now(),
                seats);
        if (!terms.insert(societyId, term)) {
            throw GovernanceException.conflict("The society already has a sitting committee term");
        }
        outbox.append(new OutboxEvent(societyId, "governance.committee.term.recorded", jsonMapper.createObjectNode()
                .put("termId", term.id().toString())
                .put("status", term.status().name())));
        return get(societyId, term.id());
    }

    @Transactional(readOnly = true)
    public CommitteeTerm get(UUID societyId, UUID termId) {
        tenantSql.setTenant(societyId);
        return terms.find(termId).orElseThrow(() -> GovernanceException.notFound("Committee term was not found"));
    }

    @Transactional(readOnly = true)
    public List<CommitteeTerm> page(UUID societyId, int page, int size) {
        tenantSql.setTenant(societyId);
        return terms.page(page, size);
    }

    /**
     * Checks seats hold only committee roles, include a secretary, have no duplicates, and belong to
     * approved resident members; returns each member's roles.
     */
    Map<UUID, Set<Role>> validSeats(UUID societyId, List<CommitteeTerm.Seat> seats) {
        if (seats == null || seats.isEmpty()) {
            throw GovernanceException.invalid("A committee needs at least one seat");
        }
        if (seats.stream().map(seat -> seat.membershipId() + ":" + seat.role()).distinct().count() != seats.size()) {
            throw GovernanceException.invalid("A committee seat is listed twice");
        }
        if (seats.stream().anyMatch(seat -> !seat.role().isCommitteeRole())) {
            throw GovernanceException.invalid("Seats can only hold SECRETARY, TREASURER or COMMITTEE_MEMBER");
        }
        if (seats.stream().noneMatch(seat -> seat.role() == Role.SECRETARY)) {
            throw GovernanceException.invalid("A committee must include a secretary");
        }
        CommitteeTerm term = new CommitteeTerm(null, CommitteeTermStatus.PROPOSED, null, null, null, null, null, seats);
        Map<UUID, Set<Role>> roles = term.rolesByMember();
        try {
            memberships.requireApprovedResidents(societyId, roles.keySet());
        } catch (MembershipAccessException exception) {
            throw GovernanceException.invalid("Every committee member must be an approved resident member of this society");
        }
        try {
            memberships.requireNoAccountants(societyId, roles.keySet());
        } catch (MembershipAccessException exception) {
            throw GovernanceException.invalid(
                    "An ACCOUNTANT cannot take a committee seat; change their roles first (SOC-51)");
        }
        return roles;
    }
}
