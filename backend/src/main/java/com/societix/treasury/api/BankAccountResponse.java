package com.societix.treasury.api;

import com.societix.treasury.domain.BankAccount;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** A bank account with its full signatory history; current signatories have no {@code effectiveTo}. */
public record BankAccountResponse(
        UUID id,
        String accountLabel,
        String bankName,
        String ifsc,
        String accountNumberLast4,
        UUID createdByMembershipId,
        Instant createdAt,
        List<UUID> currentSignatoryMembershipIds,
        List<Signatory> signatories) {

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
                account.signatories().stream()
                        .map(signatory -> new Signatory(
                                signatory.membershipId(),
                                signatory.effectiveFrom(),
                                signatory.effectiveTo(),
                                signatory.changeReference(),
                                signatory.endedReference()))
                        .toList());
    }
}
