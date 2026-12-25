package com.societix.governance.internal;

import com.societix.governance.data.CommitteeDelegationRepository;
import com.societix.governance.data.CommitteeTermRepository;
import com.societix.governance.domain.CommitteeDelegation;
import com.societix.governance.domain.CommitteeTerm;
import com.societix.governance.domain.GovernanceException;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.access.MembershipAccessException;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.identity.domain.TenantSql;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Committee leave cover (SOC-169). The Secretary records that a seat holder's role is held by another
 * member for a dated period; the role is given on the first day and taken away after the last day or
 * on revocation. Each delegation and each revocation is written to the audit chain. Access changes
 * through {@link MembershipAccess}, which gives the member a new authorization version and syncs
 * their token claims, so a token from before the change stops working.
 */
@Service
public class CommitteeDelegationService {

    static final ZoneId SOCIETY_ZONE = ZoneId.of("Asia/Kolkata");
    static final int MAX_DAYS = 366;

    private final TenantSql tenantSql;
    private final CommitteeTermRepository terms;
    private final CommitteeDelegationRepository delegations;
    private final MembershipAccess memberships;
    private final GovernanceActor actor;
    private final AuditLog auditLog;
    private final Clock clock;

    @Autowired
    public CommitteeDelegationService(
            TenantSql tenantSql,
            CommitteeTermRepository terms,
            CommitteeDelegationRepository delegations,
            MembershipAccess memberships,
            GovernanceActor actor,
            AuditLog auditLog) {
        this(tenantSql, terms, delegations, memberships, actor, auditLog, Clock.systemUTC());
    }

    CommitteeDelegationService(
            TenantSql tenantSql,
            CommitteeTermRepository terms,
            CommitteeDelegationRepository delegations,
            MembershipAccess memberships,
            GovernanceActor actor,
            AuditLog auditLog,
            Clock clock) {
        this.tenantSql = tenantSql;
        this.terms = terms;
        this.delegations = delegations;
        this.memberships = memberships;
        this.actor = actor;
        this.auditLog = auditLog;
        this.clock = clock;
    }

    /** The sitting committee, if the society has recorded one. */
    @Transactional(readOnly = true)
    public Optional<CommitteeTerm> sittingCommittee(UUID societyId) {
        tenantSql.setTenant(societyId);
        return terms.active();
    }

    /**
     * Records leave cover for the sitting committee. Only its Secretary may record it; the delegator
     * must hold {@code role} in that committee, the delegate must be another approved resident member,
     * and the period starts today or later and lasts at most {@value #MAX_DAYS} days. Cover that starts
     * today is given at once.
     */
    @Transactional
    public CommitteeDelegation delegate(
            UUID societyId,
            UUID userId,
            UUID delegatorMembershipId,
            UUID delegateMembershipId,
            Role role,
            LocalDate startsOn,
            LocalDate endsOn,
            String reason) {
        tenantSql.setTenant(societyId);
        UUID recorder = actor.membership(societyId, userId);
        CommitteeTerm term = terms.active()
                .orElseThrow(() -> GovernanceException.conflict("The society has no sitting committee recorded"));
        if (!term.seats(recorder, Role.SECRETARY)) {
            throw GovernanceException.forbidden("Only the sitting committee's Secretary can record leave cover");
        }
        LocalDate today = today();
        String cleanReason = reason == null ? "" : reason.strip();
        if (cleanReason.isEmpty() || cleanReason.length() > 500) {
            throw GovernanceException.invalid("A reason of 1 to 500 characters is required");
        }
        if (startsOn.isBefore(today)) {
            throw GovernanceException.invalid("Leave cover cannot start in the past");
        }
        if (endsOn.isBefore(startsOn)) {
            throw GovernanceException.invalid("Leave cover cannot end before it starts");
        }
        if (startsOn.plusDays(MAX_DAYS).isBefore(endsOn)) {
            throw GovernanceException.invalid("Leave cover can last at most " + MAX_DAYS + " days");
        }
        if (role == null || !role.isCommitteeRole()) {
            throw GovernanceException.invalid("Only SECRETARY, TREASURER or COMMITTEE_MEMBER can be delegated");
        }
        if (!term.seats(delegatorMembershipId, role)) {
            throw GovernanceException.invalid("The member on leave does not hold that seat in the sitting committee");
        }
        if (delegatorMembershipId.equals(delegateMembershipId)) {
            throw GovernanceException.invalid("A member cannot cover their own seat");
        }
        try {
            memberships.requireApprovedResidents(societyId, List.of(delegateMembershipId));
        } catch (MembershipAccessException exception) {
            throw GovernanceException.invalid("The cover must be an approved resident member of this society");
        }
        try {
            memberships.requireNoAccountants(societyId, List.of(delegateMembershipId));
        } catch (MembershipAccessException exception) {
            throw GovernanceException.invalid(
                    "An ACCOUNTANT cannot cover a committee seat; change their roles first (SOC-51)");
        }
        CommitteeDelegation delegation = new CommitteeDelegation(
                UUID.randomUUID(),
                term.id(),
                delegatorMembershipId,
                delegateMembershipId,
                role,
                startsOn,
                endsOn,
                cleanReason,
                recorder,
                Instant.now(clock),
                null,
                null,
                null,
                null,
                null);
        delegations.insert(societyId, delegation);
        auditLog.append(societyId, AuditLog.Action.COMMITTEE_DELEGATION_GRANTED, delegation.id());
        reconcile(societyId, today);
        return get(societyId, delegation.id());
    }

    /** Ends leave cover early. Revoking twice changes nothing. */
    @Transactional
    public CommitteeDelegation revoke(UUID societyId, UUID userId, UUID delegationId) {
        tenantSql.setTenant(societyId);
        UUID revoker = actor.membership(societyId, userId);
        CommitteeDelegation delegation = delegations.lock(delegationId)
                .orElseThrow(() -> GovernanceException.notFound("Leave cover was not found"));
        CommitteeTerm term = terms.find(delegation.termId())
                .orElseThrow(() -> GovernanceException.notFound("Leave cover was not found"));
        if (!term.seats(revoker, Role.SECRETARY)) {
            throw GovernanceException.forbidden("Only the committee's Secretary can end leave cover");
        }
        if (delegation.revokedAt() == null) {
            if (delegation.liftedAt() != null) {
                throw GovernanceException.conflict("This leave cover has already ended");
            }
            delegations.revoke(delegationId, revoker);
            auditLog.append(societyId, AuditLog.Action.COMMITTEE_DELEGATION_REVOKED, delegationId);
            reconcile(societyId, today());
        }
        return get(societyId, delegationId);
    }

    @Transactional(readOnly = true)
    public CommitteeDelegation get(UUID societyId, UUID delegationId) {
        tenantSql.setTenant(societyId);
        return delegations.find(delegationId)
                .orElseThrow(() -> GovernanceException.notFound("Leave cover was not found"));
    }

    /** The term's leave cover that runs on {@code day}. */
    @Transactional(readOnly = true)
    public List<CommitteeDelegation> coverOn(UUID societyId, UUID termId, LocalDate day) {
        tenantSql.setTenant(societyId);
        return delegations.coveringOn(termId, day);
    }

    /** The sitting committee's leave cover, newest first; empty without a sitting committee. */
    @Transactional(readOnly = true)
    public List<CommitteeDelegation> page(UUID societyId, int page, int size) {
        tenantSql.setTenant(societyId);
        return terms.active().map(term -> delegations.forTerm(term.id(), page, size)).orElse(List.of());
    }

    /**
     * Brings committee access in line with the society's leave cover on {@code today}: gives the role
     * for cover that has started, and takes it away for cover that is over, revoked, or belongs to a
     * committee that has handed over. A role is taken away only if the delegation gave it, no other
     * running cover gives it, and the delegate does not hold that seat. Runs in the caller's
     * transaction and can run any number of times.
     */
    @Transactional
    public void reconcile(UUID societyId, LocalDate today) {
        tenantSql.setTenant(societyId);
        List<CommitteeDelegation> open = delegations.open();
        if (open.isEmpty()) {
            return;
        }
        Optional<CommitteeTerm> sitting = terms.active();
        // First give every cover that runs today, so a cover that ends today can hand over to it.
        for (CommitteeDelegation delegation : open) {
            boolean ofSittingCommittee = sitting.map(term -> term.id().equals(delegation.termId())).orElse(false);
            if (!ofSittingCommittee) {
                // The handover has already reset committee access; only the record is closed.
                delegations.markLifted(delegation.id());
            } else if (delegation.coversOn(today) && delegation.appliedAt() == null) {
                MembershipAccess.CommitteeGrant grant = memberships.grantCommitteeRole(
                        societyId, delegation.delegateMembershipId(), delegation.role());
                if (grant == MembershipAccess.CommitteeGrant.NOT_ELIGIBLE) {
                    // The delegate was suspended or left, or became an ACCOUNTANT (SOC-51), after the
                    // cover was approved. The cover gives
                    // nothing now; it is tried again on the next run (the delegate may be reinstated)
                    // and is closed once it is over. Other cover and expiries are not held up.
                    continue;
                }
                delegations.markApplied(delegation.id(), grant == MembershipAccess.CommitteeGrant.ADDED);
            }
        }
        if (sitting.isEmpty()) {
            return;
        }
        List<CommitteeDelegation> current = delegations.open();
        for (CommitteeDelegation delegation : current) {
            if (delegation.revokedAt() != null || today.isAfter(delegation.endsOn())) {
                lift(societyId, delegation, sitting.get(), current, today);
            }
        }
    }

    private void lift(
            UUID societyId, CommitteeDelegation delegation, CommitteeTerm sitting,
            List<CommitteeDelegation> open, LocalDate today) {
        boolean stillGiven = sitting.seats(delegation.delegateMembershipId(), delegation.role())
                || open.stream().anyMatch(other -> !other.id().equals(delegation.id())
                        && other.termId().equals(sitting.id())
                        && other.delegateMembershipId().equals(delegation.delegateMembershipId())
                        && other.role() == delegation.role()
                        && other.coversOn(today));
        if (Boolean.TRUE.equals(delegation.roleAdded()) && !stillGiven) {
            memberships.revokeCommitteeRole(societyId, delegation.delegateMembershipId(), delegation.role());
        } else if (Boolean.TRUE.equals(delegation.roleAdded())) {
            // Another running cover now gives the role; it takes the duty of taking it away. A seat
            // the delegate holds needs no one to take it away.
            open.stream()
                    .filter(other -> !other.id().equals(delegation.id())
                            && other.termId().equals(sitting.id())
                            && other.delegateMembershipId().equals(delegation.delegateMembershipId())
                            && other.role() == delegation.role() && other.coversOn(today))
                    .findFirst()
                    .ifPresent(other -> delegations.markRoleAdded(other.id()));
        }
        delegations.markLifted(delegation.id());
    }

    LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), SOCIETY_ZONE);
    }
}
