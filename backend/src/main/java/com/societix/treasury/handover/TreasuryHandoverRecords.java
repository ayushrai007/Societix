package com.societix.treasury.handover;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Treasury records for a committee handover (SOC-164). */
public interface TreasuryHandoverRecords {

    /** Every vendor contract that has not been terminated, with the payouts made under it. */
    List<ContractRecord> contracts(UUID societyId);

    /** Every bank account with signatories in effect and scheduled after the supplied date. */
    List<BankAccountRecord> bankAccounts(UUID societyId, LocalDate asOf);

    /** Vendor payouts that are requested, approved or submitted but not yet executed. */
    List<OpenPayoutRecord> openPayouts(UUID societyId);

    /**
     * Confirms each id is a bank account of the society.
     *
     * @throws TreasuryHandoverException if one is not
     */
    void requireBankAccounts(UUID societyId, Collection<UUID> bankAccountIds);

    void requireNoSignatoryChangesAfter(UUID societyId, Collection<UUID> bankAccountIds, LocalDate date);

    /**
     * Makes {@code membershipIds} the account's only signatories from {@code effectiveFrom}, ending
     * the others on that date, in the caller's transaction.
     *
     * @throws TreasuryHandoverException if the account is unknown, the members are not approved
     *     residents, or the date is before the account's latest signatory change
     */
    void replaceSignatories(
            UUID societyId, UUID bankAccountId, Set<UUID> membershipIds, LocalDate effectiveFrom, String changeReference);

    record ContractRecord(
            UUID contractId,
            UUID vendorId,
            String vendorReference,
            String vendorName,
            String scope,
            long contractValueMinor,
            LocalDate startsOn,
            LocalDate endsOn,
            String renewalType,
            Integer renewalNoticeDays,
            String documentReference,
            long executedPayoutsNetMinor,
            int executedPayoutCount,
            int pendingPayoutCount) {}

    record BankAccountRecord(
            UUID bankAccountId,
            String accountLabel,
            String bankName,
            String ifsc,
            String accountNumberLast4,
            List<SignatoryRecord> currentSignatories,
            List<SignatoryRecord> scheduledSignatories) {

        public BankAccountRecord {
            currentSignatories = List.copyOf(currentSignatories);
            scheduledSignatories = List.copyOf(scheduledSignatories);
        }
    }

    record SignatoryRecord(UUID membershipId, LocalDate effectiveFrom, LocalDate effectiveTo, String changeReference) {}

    record OpenPayoutRecord(UUID payoutId, String vendorReference, LocalDate payoutDate, long netAmountMinor, String status) {}
}
