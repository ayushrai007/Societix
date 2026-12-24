package com.societix.treasury.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * A society bank account. Only the last four digits of the account number are ever held, so a full
 * account number cannot appear in a log, an error, an event or a handover pack.
 */
public record BankAccount(
        UUID id,
        UUID tenantId,
        String accountLabel,
        String bankName,
        String ifsc,
        String accountNumberLast4,
        UUID createdByMembershipId,
        Instant createdAt,
        List<Signatory> signatories,
        long version) {

    public BankAccount {
        signatories = List.copyOf(signatories);
    }

    /** One signatory period: the member may sign from {@code effectiveFrom} until {@code effectiveTo}. */
    public record Signatory(
            UUID membershipId,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String changeReference,
            String endedReference) {

        public boolean inEffectOn(LocalDate date) {
            return !effectiveFrom.isAfter(date) && (effectiveTo == null || date.isBefore(effectiveTo));
        }
    }

    public List<Signatory> currentSignatories() {
        return signatoriesInEffectOn(LocalDate.now(ZoneOffset.UTC));
    }

    public List<Signatory> signatoriesInEffectOn(LocalDate date) {
        return signatories.stream().filter(signatory -> signatory.inEffectOn(date)).toList();
    }

    public List<Signatory> scheduledSignatoriesAfter(LocalDate date) {
        return signatories.stream().filter(signatory -> signatory.effectiveFrom().isAfter(date)).toList();
    }
}
