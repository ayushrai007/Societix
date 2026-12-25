package com.societix.treasury.internal;

import com.societix.platform.identity.domain.TenantSql;
import com.societix.treasury.data.BankAccountRepository;
import com.societix.treasury.data.VendorContractRepository;
import com.societix.treasury.data.VendorPayoutRepository;
import com.societix.treasury.domain.TreasuryRecordException;
import com.societix.treasury.domain.TreasuryRecordNotFoundException;
import com.societix.treasury.handover.TreasuryHandoverException;
import com.societix.treasury.handover.TreasuryHandoverRecords;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The treasury side of a committee handover; every call joins the caller's transaction. */
@Service
class TreasuryHandoverRecordsService implements TreasuryHandoverRecords {

    private final TenantSql tenantSql;
    private final VendorContractRepository contracts;
    private final BankAccountRepository accounts;
    private final VendorPayoutRepository payouts;
    private final BankAccountService bankAccounts;

    TreasuryHandoverRecordsService(
            TenantSql tenantSql,
            VendorContractRepository contracts,
            BankAccountRepository accounts,
            VendorPayoutRepository payouts,
            BankAccountService bankAccounts) {
        this.tenantSql = tenantSql;
        this.contracts = contracts;
        this.accounts = accounts;
        this.payouts = payouts;
        this.bankAccounts = bankAccounts;
    }

    @Override
    @Transactional(readOnly = true)
    public List<ContractRecord> contracts(UUID societyId) {
        tenantSql.setTenant(societyId);
        return contracts.notTerminated().stream()
                .map(contract -> new ContractRecord(
                        contract.id(),
                        contract.vendorId(),
                        contract.vendorReference(),
                        contract.vendorName(),
                        contract.scope(),
                        contract.contractValueMinor(),
                        contract.startsOn(),
                        contract.endsOn(),
                        contract.renewalType().name(),
                        contract.renewalNoticeDays(),
                        contract.documentReference(),
                        contract.payouts().executedNetMinor(),
                        contract.payouts().executedCount(),
                        contract.payouts().pendingCount()))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<BankAccountRecord> bankAccounts(UUID societyId, LocalDate asOf) {
        tenantSql.setTenant(societyId);
        return accounts.all().stream()
                .map(account -> new BankAccountRecord(
                        account.id(),
                        account.accountLabel(),
                        account.bankName(),
                        account.ifsc(),
                        account.accountNumberLast4(),
                        account.signatoriesInEffectOn(asOf).stream()
                                .map(TreasuryHandoverRecordsService::signatoryRecord)
                                .toList(),
                        account.scheduledSignatoriesAfter(asOf).stream()
                                .map(TreasuryHandoverRecordsService::signatoryRecord)
                                .toList()))
                .toList();
    }

    private static SignatoryRecord signatoryRecord(com.societix.treasury.domain.BankAccount.Signatory signatory) {
        return new SignatoryRecord(
                signatory.membershipId(), signatory.effectiveFrom(), signatory.effectiveTo(), signatory.changeReference());
    }

    @Override
    @Transactional(readOnly = true)
    public List<OpenPayoutRecord> openPayouts(UUID societyId) {
        tenantSql.setTenant(societyId);
        return payouts.notExecuted().stream()
                .map(payout -> new OpenPayoutRecord(
                        payout.id(),
                        payout.vendorReference(),
                        payout.payoutDate(),
                        payout.netAmountMinor(),
                        payout.status().name()))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public void requireBankAccounts(UUID societyId, Collection<UUID> bankAccountIds) {
        tenantSql.setTenant(societyId);
        for (UUID accountId : Set.copyOf(bankAccountIds)) {
            if (!accounts.exists(accountId)) {
                throw new TreasuryHandoverException("Bank account was not found in this society");
            }
        }
    }

    @Override
    @Transactional(readOnly = true)
    public void requireNoSignatoryChangesAfter(UUID societyId, Collection<UUID> bankAccountIds, LocalDate date) {
        tenantSql.setTenant(societyId);
        List<UUID> orderedAccountIds = bankAccountIds.stream().distinct().sorted().toList();
        for (UUID accountId : orderedAccountIds) {
            if (!accounts.lock(accountId)) {
                throw new TreasuryHandoverException("Bank account " + accountId + " was not found in this society");
            }
        }
        for (UUID accountId : orderedAccountIds) {
            LocalDate latest = accounts.latestSignatoryStart(accountId);
            if (latest != null && latest.isAfter(date)) {
                throw new TreasuryHandoverException("Bank account " + accountId + " has a signatory change after " + date);
            }
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void replaceSignatories(
            UUID societyId, UUID bankAccountId, Set<UUID> membershipIds, LocalDate effectiveFrom, String changeReference) {
        try {
            bankAccounts.replaceSignatories(societyId, bankAccountId, membershipIds, effectiveFrom, changeReference);
        } catch (TreasuryRecordException | TreasuryRecordNotFoundException exception) {
            throw new TreasuryHandoverException(exception.getMessage());
        }
    }
}
