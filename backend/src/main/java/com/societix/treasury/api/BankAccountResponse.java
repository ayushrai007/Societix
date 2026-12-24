package com.societix.treasury.api;

import com.societix.treasury.domain.BankAccount;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** A bank account with its current, scheduled and historical signatories. */
public record BankAccountResponse(
        UUID id,
        String accountLabel,
        String bankName,
        String ifsc,
        String accountNumberLast4,
        UUID createdByMembershipId,
        Instant createdAt,
        List<UUID> currentSignatoryMembershipIds,
        List<Signatory> scheduledSignatories,
        List<Signatory> signatories,
        long version) {

    public record Signatory(
            UUID membershipId, LocalDate effectiveFrom, LocalDate effectiveTo, String changeReference, String endedReference) {}

    static BankAccountResponse from(BankAccount account) {
        return new BankAccountResponse(
                account.id(),
                account.accountLabel(),
                account.bankName(),
                account.ifsc(),
                account.accountNumberLast4(),
                account.createdByMembershipId(),
                account.createdAt(),
                account.currentSignatories().stream().map(BankAccount.Signatory::membershipId).toList(),
                account.scheduledSignatoriesAfter(LocalDate.now(java.time.ZoneOffset.UTC)).stream()
                        .map(BankAccountResponse::from)
                        .toList(),
                account.signatories().stream()
                        .map(BankAccountResponse::from)
                        .toList(),
                account.version());
    }

    private static Signatory from(BankAccount.Signatory signatory) {
        return new Signatory(
                signatory.membershipId(),
                signatory.effectiveFrom(),
                signatory.effectiveTo(),
                signatory.changeReference(),
                signatory.endedReference());
    }
}
