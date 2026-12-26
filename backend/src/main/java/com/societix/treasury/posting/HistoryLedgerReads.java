package com.societix.treasury.posting;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Ledger and period reads that let the history import check what it posted against its source (SOC-202),
 * and the parallel run compare the old system's figures with the ledger (SOC-203). Every method joins the
 * caller's transaction and reads only the given society.
 */
public interface HistoryLedgerReads {

    /** The date of the journal posted under {@code import:<sourceType>:<sourceKey>}, if there is one. */
    Optional<LocalDate> postedDate(UUID tenantId, String sourceType, String sourceKey);

    /** The codes among {@code codes} that are ledger accounts of the society, active or not. */
    Set<String> accountCodes(UUID tenantId, Collection<String> codes);

    /** The accounting periods of the society that end between {@code from} and {@code to}, inclusive, by date. */
    List<PeriodEnd> periodsEndingBetween(UUID tenantId, LocalDate from, LocalDate to);

    /** The codes of the accounts that the import's journals post to. */
    Set<String> accountsPostedBy(UUID tenantId, ImportedSource source);

    /**
     * Per account and date, the ledger's totals for every entry on or before {@code through}, for the
     * given accounts, split into the import's own opening journal, the import's other journals and every
     * other entry.
     */
    List<DailyTotal> dailyTotals(UUID tenantId, Collection<String> accountCodes, LocalDate through, ImportedSource source);

    /**
     * Per account, the ledger's totals for every entry dated on or before {@code through}, whoever posted it
     * (SOC-203): everything dated before {@code from} as one total on the day before {@code from}, then one
     * total per date from {@code from}. The import split is not made, so the opening and other amounts are
     * zero.
     */
    List<DailyTotal> ledgerTotals(UUID tenantId, LocalDate from, LocalDate through);

    /** One accounting period, as the period read API lists it. */
    record PeriodEnd(long periodId, LocalDate startsOn, LocalDate endsOn, String status) {}

    /**
     * The journals one import posted: {@code source_type} and the {@code source_ref}s of its vouchers, and
     * the source key of its opening journal when it has one.
     */
    record ImportedSource(String sourceType, Set<String> voucherKeys, String openingKey) {

        public ImportedSource {
            voucherKeys = Set.copyOf(voucherKeys);
        }
    }

    /**
     * Totals in paise for one account on one date.
     *
     * @param debitMinor every debit on the date
     * @param creditMinor every credit on the date
     * @param openingDebitMinor the debits of the import's opening journal on the date
     * @param openingCreditMinor the credits of the import's opening journal on the date
     * @param otherNetMinor debits less credits of the entries the import did not post
     */
    record DailyTotal(
            String accountCode,
            LocalDate date,
            long debitMinor,
            long creditMinor,
            long openingDebitMinor,
            long openingCreditMinor,
            long otherNetMinor) {}
}
