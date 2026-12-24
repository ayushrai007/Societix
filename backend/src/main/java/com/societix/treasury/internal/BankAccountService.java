package com.societix.treasury.internal;

import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.access.MembershipAccessException;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.BankAccountRepository;
import com.societix.treasury.domain.BankAccount;
import com.societix.treasury.domain.TreasuryRecordException;
import com.societix.treasury.domain.TreasuryRecordNotFoundException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Society bank accounts and their signatories (SOC-164).
 *
 * <p>Signatory rows are never deleted: a change ends the current rows on the change date and inserts
 * the new ones, so the history of who could sign, and why it changed, is kept. Every change appends
 * a {@code BANK_SIGNATORIES_CHANGED} entry to the tamper-evident audit log (SOC-40), whose operation
 * id is the event's {@code changeId}. Logs and events carry
 * ids only; the account is identified by its label and last four digits, never a full number.
 */
@Service
public class BankAccountService {

    static final int MAX_SIGNATORIES = 10;

    private final TenantSql tenantSql;
    private final BankAccountRepository accounts;
    private final MembershipAccess memberships;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;
    private final AuditLog auditLog;

    public BankAccountService(
            TenantSql tenantSql,
            BankAccountRepository accounts,
            MembershipAccess memberships,
            OutboxWriter outbox,
            JsonMapper jsonMapper,
            AuditLog auditLog) {
        this.auditLog = auditLog;
        this.tenantSql = tenantSql;
        this.accounts = accounts;
        this.memberships = memberships;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    public record NewBankAccount(
            String accountLabel,
            String bankName,
            String ifsc,
            String accountNumberLast4,
            Set<UUID> signatoryMembershipIds,
            LocalDate signatoriesEffectiveFrom) {}

    @Transactional
    public BankAccount create(UUID societyId, UUID userId, NewBankAccount request) {
        tenantSql.setTenant(societyId);
        UUID membershipId = actor(societyId, userId);
        Set<UUID> signatories = validSignatories(societyId, request.signatoryMembershipIds());
        BankAccount account = new BankAccount(
                UUID.randomUUID(),
                societyId,
                request.accountLabel().trim(),
                request.bankName().trim(),
                request.ifsc().trim(),
                request.accountNumberLast4(),
                membershipId,
                Instant.now(),
                List.of(),
                0);
        if (!accounts.insert(account)) {
            throw TreasuryRecordException.conflict("The society already has a bank account with this label");
        }
        for (UUID signatory : signatories) {
            accounts.addSignatory(
                    societyId, account.id(), signatory, request.signatoriesEffectiveFrom(), "bank-account-created");
        }
        outbox.append(new OutboxEvent(societyId, "treasury.bank-account.recorded", jsonMapper.createObjectNode()
                .put("bankAccountId", account.id().toString())));
        signatoriesChangedEvent(societyId, account.id(), signatories, request.signatoriesEffectiveFrom(), "bank-account-created");
        return get(societyId, account.id());
    }

    @Transactional(readOnly = true)
    public BankAccount get(UUID societyId, UUID accountId) {
        tenantSql.setTenant(societyId);
        return accounts.find(accountId).orElseThrow(() -> new TreasuryRecordNotFoundException("Bank account was not found"));
    }

    @Transactional(readOnly = true)
    public List<BankAccount> page(UUID societyId, int page, int size) {
        tenantSql.setTenant(societyId);
        return accounts.page(page, size);
    }

    /**
     * A signatory change requested directly by a treasurer or secretary, outside a handover. It starts
     * today or later: a direct change never rewrites who could sign on a past day.
     */
    @Transactional
    public BankAccount changeSignatories(
            UUID societyId, UUID userId, UUID accountId, Set<UUID> membershipIds, LocalDate effectiveFrom,
            long expectedVersion) {
        tenantSql.setTenant(societyId);
        UUID membershipId = actor(societyId, userId);
        if (!accounts.lock(accountId)) {
            throw new TreasuryRecordNotFoundException("Bank account was not found");
        }
        BankAccount current = get(societyId, accountId);
        // The set replaces the whole list, so it must come from the list as it stands now.
        if (current.version() != expectedVersion) {
            throw TreasuryRecordException.staleVersion("bank account", current.version());
        }
        if (effectiveFrom.isBefore(LocalDate.now(ZoneOffset.UTC))) {
            throw TreasuryRecordException.invalid("A signatory change cannot take effect before today");
        }
        replaceSignatories(societyId, accountId, membershipIds, effectiveFrom, "signatory-change:" + membershipId);
        return get(societyId, accountId);
    }

    /**
     * Replaces the account's current signatories in the caller's transaction. Members who stay keep
     * their original row; a replacement with the same set changes nothing.
     */
    @Transactional
    public void replaceSignatories(
            UUID societyId, UUID accountId, Set<UUID> membershipIds, LocalDate effectiveFrom, String changeReference) {
        tenantSql.setTenant(societyId);
        if (!accounts.lock(accountId)) {
            throw new TreasuryRecordNotFoundException("Bank account was not found");
        }
        Set<UUID> next = validSignatories(societyId, membershipIds);
        LocalDate latest = accounts.latestSignatoryStart(accountId);
        if (latest != null && effectiveFrom.isBefore(latest)) {
            throw TreasuryRecordException.invalid(
                    "A signatory change cannot take effect before the account's latest signatory change");
        }
        Set<UUID> current = new TreeSet<>(accounts.signatoriesInEffectOn(accountId, effectiveFrom));
        if (current.equals(next)) {
            return;
        }
        if (effectiveFrom.equals(latest)) {
            throw TreasuryRecordException.conflict(
                    "A different signatory change already takes effect on " + effectiveFrom);
        }
        for (UUID leaving : current) {
            if (!next.contains(leaving)) {
                accounts.endSignatory(accountId, leaving, effectiveFrom, changeReference);
            }
        }
        for (UUID joining : next) {
            if (!current.contains(joining)) {
                accounts.addSignatory(societyId, accountId, joining, effectiveFrom, changeReference);
            }
        }
        accounts.advanceVersion(accountId);
        signatoriesChangedEvent(societyId, accountId, next, effectiveFrom, changeReference);
    }

    private Set<UUID> validSignatories(UUID societyId, Set<UUID> membershipIds) {
        if (membershipIds == null || membershipIds.isEmpty() || membershipIds.size() > MAX_SIGNATORIES) {
            throw TreasuryRecordException.invalid("A bank account needs between 1 and " + MAX_SIGNATORIES + " signatories");
        }
        try {
            memberships.requireApprovedResidents(societyId, membershipIds);
        } catch (MembershipAccessException exception) {
            throw TreasuryRecordException.invalid("Every signatory must be an approved resident member of this society");
        }
        return new TreeSet<>(membershipIds);
    }

    private void signatoriesChangedEvent(
            UUID societyId, UUID accountId, Set<UUID> signatories, LocalDate effectiveFrom, String changeReference) {
        UUID changeId = UUID.randomUUID();
        auditLog.append(societyId, AuditLog.Action.BANK_SIGNATORIES_CHANGED, changeId);
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("changeId", changeId.toString())
                .put("bankAccountId", accountId.toString())
                .put("effectiveFrom", effectiveFrom.toString())
                .put("changeReference", changeReference);
        ArrayNode members = payload.putArray("signatoryMembershipIds");
        signatories.forEach(id -> members.add(id.toString()));
        outbox.append(new OutboxEvent(societyId, "treasury.bank-signatories.changed", payload));
    }

    private UUID actor(UUID societyId, UUID userId) {
        return memberships.approvedMembershipOf(societyId, userId)
                .orElseThrow(() -> new AccessDeniedException("An approved society membership is required"));
    }
}
