package com.societix.migration.imports;

import com.societix.migration.source.SourceVoucher;
import com.societix.migration.source.SourceVoucherLine;
import com.societix.treasury.posting.HistoryLedgerReads.DailyTotal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Compares an import's source totals with the ledger, per account and checkpoint (SOC-202). Pure
 * arithmetic on what the service read: no database, no clock.
 *
 * <p>Checkpoints: {@code OPENING} on the opening date (the source's opening balances against the
 * ledger before that date plus the import's opening journal), one {@code PERIOD_END} for every period
 * that ends inside the import, {@code LAST_DATE} on the last imported date when no period ends there,
 * and {@code STATED_CLOSING} on the last imported date when the file states closing balances. Every
 * window line also compares the debits and credits inside it, so entries that cancel out still show.
 *
 * <p>Every account the import touches gets a line at every checkpoint, whatever its status, and every
 * source ledger with amounts but no mapping gets an {@code UNVERIFIABLE} line: nothing is left out.
 */
final class VerificationCalculator {

    private VerificationCalculator() {}

    enum Checkpoint { OPENING, PERIOD_END, LAST_DATE, STATED_CLOSING }

    enum LineStatus { MATCHED, MISMATCHED, UNVERIFIABLE }

    enum Reason {
        /** The amounts differ and entries outside the import do not explain it. */
        AMOUNTS_DIFFER,
        /** Without the entries this import did not post, the balance would match the source. */
        OTHER_LEDGER_ENTRIES,
        /** The import's journals post to an account that no mapped source ledger names. */
        NOT_IN_SOURCE,
        /** A mapped account code is not a ledger account of the society. */
        ACCOUNT_NOT_IN_LEDGER,
        /** A source ledger with amounts has no mapping, so it has no ledger account to compare. */
        UNMAPPED_SOURCE_LEDGER,
        /** The file states a closing balance for some, but not all, of the ledgers mapped to the account. */
        STATED_CLOSING_INCOMPLETE
    }

    /**
     * What the service read.
     *
     * @param openingDate the date of the import's opening journal, else its first voucher date
     * @param lastDate the last imported voucher date, else the opening date
     * @param periodEnds the end dates of the society's periods between the opening and last dates
     * @param openingByLedger each source ledger's opening balance, debit positive
     * @param statedClosingByLedger each source ledger's stated closing balance, debit positive; a ledger the
     *     file names without one is absent
     * @param anyStatedClosing whether the file states any closing balance
     * @param accountOfLedger the account code of every mapped source ledger
     * @param vouchers the postable vouchers (not cancelled)
     * @param accountsPostedByImport the accounts the import's journals post to in the ledger
     * @param existingAccounts which of the codes are ledger accounts of the society
     * @param ledgerDays the ledger's daily totals for the accounts, up to the last date
     * @param openingBalanceOnly true for a later file whose opening balances were compared at its commit
     *     instead of posted (SOC-200, decided 2026-12-26): the ledger before its opening date holds the
     *     earlier files' gross entries, so its {@code OPENING} line compares balances only
     * @param openingCarry for such a later file, per account, what the ledger holds before the opening date
     *     beyond what its opening balance was compared with ({@link LaterFileOpening#carried}): an income or
     *     expense account's earlier years' balance, and the negated earlier years' net on the surplus account.
     *     It is added to the source's opening balance, so the running balances line up; empty otherwise
     */
    record Inputs(
            LocalDate openingDate,
            LocalDate lastDate,
            Collection<LocalDate> periodEnds,
            Map<String, Long> openingByLedger,
            Map<String, Long> statedClosingByLedger,
            boolean anyStatedClosing,
            Map<String, String> accountOfLedger,
            List<SourceVoucher> vouchers,
            Set<String> accountsPostedByImport,
            Set<String> existingAccounts,
            List<DailyTotal> ledgerDays,
            boolean openingBalanceOnly,
            Map<String, Long> openingCarry) {

        Inputs(
                LocalDate openingDate,
                LocalDate lastDate,
                Collection<LocalDate> periodEnds,
                Map<String, Long> openingByLedger,
                Map<String, Long> statedClosingByLedger,
                boolean anyStatedClosing,
                Map<String, String> accountOfLedger,
                List<SourceVoucher> vouchers,
                Set<String> accountsPostedByImport,
                Set<String> existingAccounts,
                List<DailyTotal> ledgerDays) {
            this(openingDate, lastDate, periodEnds, openingByLedger, statedClosingByLedger, anyStatedClosing,
                    accountOfLedger, vouchers, accountsPostedByImport, existingAccounts, ledgerDays, false, Map.of());
        }
    }

    /** One compared line. Source or ledger amounts are null where that side cannot be read. */
    record Line(
            Checkpoint checkpoint,
            LocalDate fromDate,
            LocalDate asOfDate,
            String accountCode,
            String sourceLedger,
            Long sourceDebitMinor,
            Long sourceCreditMinor,
            Long sourceBalanceMinor,
            Long ledgerDebitMinor,
            Long ledgerCreditMinor,
            Long ledgerBalanceMinor,
            Long otherBalanceMinor,
            Long differenceMinor,
            LineStatus status,
            Reason reason) {}

    private record Window(Checkpoint checkpoint, LocalDate from, LocalDate asOf) {}

    /** The accounts every checkpoint compares, before the unmapped ledgers. */
    static Set<String> accountsToCompare(Inputs in) {
        Set<String> accounts = new TreeSet<>(in.accountsPostedByImport());
        for (String ledger : ledgersWithAmounts(in)) {
            String account = in.accountOfLedger().get(ledger);
            if (account != null) {
                accounts.add(account);
            }
        }
        return accounts;
    }

    static List<Line> compare(Inputs in) {
        List<Window> windows = windows(in);
        Set<String> withAmounts = ledgersWithAmounts(in);
        Set<String> accounts = accountsToCompare(in);
        Set<String> mappedAccounts = new TreeSet<>();
        withAmounts.forEach(ledger -> {
            if (in.accountOfLedger().containsKey(ledger)) {
                mappedAccounts.add(in.accountOfLedger().get(ledger));
            }
        });
        Set<String> unmapped = new TreeSet<>();
        for (String ledger : withAmounts) {
            if (!in.accountOfLedger().containsKey(ledger)) {
                unmapped.add(ledger);
            }
        }

        // Source amounts per account, and per unmapped ledger.
        Map<String, Side> accountSource = new HashMap<>();
        Map<String, Side> ledgerSource = new HashMap<>();
        accounts.forEach(account -> accountSource.put(account, new Side()));
        unmapped.forEach(ledger -> ledgerSource.put(ledger, new Side()));
        in.openingByLedger().forEach((ledger, balance) -> sourceSide(in, ledger, accountSource, ledgerSource)
                .addOpening(balance));
        // A later file: Tally restarted its income and expense ledgers at zero and carries the earlier years' net
        // in its Profit & Loss ledger, while the ledger keeps them running (rule 3, decided 2026-12-26).
        in.openingCarry().forEach((account, carried) -> {
            Side side = accountSource.get(account);
            if (side != null) {
                side.addOpening(carried);
            }
        });
        for (SourceVoucher voucher : in.vouchers()) {
            for (SourceVoucherLine line : voucher.lines()) {
                if (line.debitMinor() == 0 && line.creditMinor() == 0) {
                    continue;
                }
                sourceSide(in, line.ledgerName(), accountSource, ledgerSource)
                        .addMove(voucher.date(), line.debitMinor(), line.creditMinor());
            }
        }
        Map<String, Long> statedByAccount = new HashMap<>();
        Set<String> statedIncomplete = new TreeSet<>();
        if (in.anyStatedClosing()) {
            Set<String> ledgersOfAccounts = new TreeSet<>(in.openingByLedger().keySet());
            in.vouchers().forEach(voucher -> voucher.lines().forEach(line -> ledgersOfAccounts.add(line.ledgerName())));
            accounts.forEach(account -> statedByAccount.put(account, 0L));
            for (String ledger : ledgersOfAccounts) {
                String account = in.accountOfLedger().get(ledger);
                if (account == null || !statedByAccount.containsKey(account)) {
                    continue;
                }
                Long stated = in.statedClosingByLedger().get(ledger);
                if (stated == null) {
                    statedIncomplete.add(account);
                } else {
                    statedByAccount.merge(account, stated, Math::addExact);
                }
            }
        }

        // Ledger amounts per account.
        Map<String, Side> accountLedger = new HashMap<>();
        Map<String, long[]> openingJournal = new HashMap<>();
        accounts.forEach(account -> accountLedger.put(account, new Side()));
        for (DailyTotal day : in.ledgerDays()) {
            Side side = accountLedger.get(day.accountCode());
            if (side == null) {
                continue;
            }
            side.addMove(day.date(), day.debitMinor(), day.creditMinor());
            side.addOther(day.date(), day.otherNetMinor());
            if (day.date().equals(in.openingDate())) {
                long[] opening = openingJournal.computeIfAbsent(day.accountCode(), code -> new long[2]);
                opening[0] = Math.addExact(opening[0], day.openingDebitMinor());
                opening[1] = Math.addExact(opening[1], day.openingCreditMinor());
            }
        }

        List<Line> lines = new ArrayList<>();
        for (Window window : windows) {
            for (String account : accounts) {
                Side source = accountSource.get(account);
                Long stated = window.checkpoint() == Checkpoint.STATED_CLOSING ? statedByAccount.get(account) : null;
                Amounts sourceAmounts = source.amounts(window, in.openingDate(), null, stated);
                if (!in.existingAccounts().contains(account)) {
                    lines.add(unverifiable(window, account, null, sourceAmounts, Reason.ACCOUNT_NOT_IN_LEDGER));
                    continue;
                }
                if (window.checkpoint() == Checkpoint.STATED_CLOSING && statedIncomplete.contains(account)) {
                    Amounts ledgerAmounts = accountLedger.get(account).amounts(window, in.openingDate(), null, null);
                    lines.add(new Line(window.checkpoint(), window.from(), window.asOf(), account, null, null, null, null,
                            null, null, ledgerAmounts.balance(), ledgerAmounts.other(), null,
                            LineStatus.UNVERIFIABLE, Reason.STATED_CLOSING_INCOMPLETE));
                    continue;
                }
                Amounts ledgerAmounts = accountLedger.get(account)
                        .amounts(window, in.openingDate(), openingJournal.getOrDefault(account, new long[2]), null);
                boolean balanceOnly = window.checkpoint() == Checkpoint.STATED_CLOSING
                        || (window.checkpoint() == Checkpoint.OPENING && in.openingBalanceOnly());
                lines.add(compared(
                        window, account, sourceAmounts, ledgerAmounts, mappedAccounts.contains(account), balanceOnly));
            }
            for (String ledger : unmapped) {
                Long stated = window.checkpoint() == Checkpoint.STATED_CLOSING
                        ? in.statedClosingByLedger().get(ledger) : null;
                if (window.checkpoint() == Checkpoint.STATED_CLOSING && stated == null) {
                    lines.add(new Line(window.checkpoint(), window.from(), window.asOf(), null, ledger, null, null, null,
                            null, null, null, null, null, LineStatus.UNVERIFIABLE, Reason.UNMAPPED_SOURCE_LEDGER));
                    continue;
                }
                Amounts sourceAmounts = ledgerSource.get(ledger).amounts(window, in.openingDate(), null, stated);
                lines.add(unverifiable(window, null, ledger, sourceAmounts, Reason.UNMAPPED_SOURCE_LEDGER));
            }
        }
        return lines;
    }

    /** Ledgers with an opening balance, a voucher amount or a non-zero stated closing balance. */
    private static Set<String> ledgersWithAmounts(Inputs in) {
        Set<String> ledgers = new TreeSet<>();
        in.openingByLedger().forEach((ledger, balance) -> {
            if (balance != 0) {
                ledgers.add(ledger);
            }
        });
        in.statedClosingByLedger().forEach((ledger, balance) -> {
            if (balance != null && balance != 0) {
                ledgers.add(ledger);
            }
        });
        for (SourceVoucher voucher : in.vouchers()) {
            for (SourceVoucherLine line : voucher.lines()) {
                if (line.debitMinor() != 0 || line.creditMinor() != 0) {
                    ledgers.add(line.ledgerName());
                }
            }
        }
        return ledgers;
    }

    private static Side sourceSide(
            Inputs in, String ledger, Map<String, Side> accountSource, Map<String, Side> ledgerSource) {
        String account = in.accountOfLedger().get(ledger);
        Side side = account == null ? ledgerSource.get(ledger) : accountSource.get(account);
        // A ledger without amounts has no side; adding zero to a throwaway one changes nothing.
        return side == null ? new Side() : side;
    }

    private static List<Window> windows(Inputs in) {
        List<Window> windows = new ArrayList<>();
        if (in.openingDate() == null) {
            return windows;
        }
        windows.add(new Window(Checkpoint.OPENING, null, in.openingDate()));
        LocalDate from = in.openingDate();
        for (LocalDate end : new TreeSet<>(in.periodEnds())) {
            if (end.isBefore(in.openingDate()) || end.isAfter(in.lastDate())) {
                continue;
            }
            windows.add(new Window(Checkpoint.PERIOD_END, from, end));
            from = end.plusDays(1);
        }
        if (!from.isAfter(in.lastDate())) {
            windows.add(new Window(Checkpoint.LAST_DATE, from, in.lastDate()));
        }
        if (in.anyStatedClosing()) {
            windows.add(new Window(Checkpoint.STATED_CLOSING, null, in.lastDate()));
        }
        return windows;
    }

    private static Line compared(
            Window window, String account, Amounts source, Amounts ledger, boolean inSource, boolean balanceOnly) {
        boolean equal = balanceOnly
                ? source.balance() == ledger.balance()
                : source.debit().equals(ledger.debit()) && source.credit().equals(ledger.credit())
                        && source.balance() == ledger.balance();
        long difference = Math.subtractExact(ledger.balance(), source.balance());
        Reason reason = null;
        if (!equal) {
            if (!inSource) {
                reason = Reason.NOT_IN_SOURCE;
            } else if (ledger.other() != 0 && Math.subtractExact(ledger.balance(), ledger.other()) == source.balance()) {
                reason = Reason.OTHER_LEDGER_ENTRIES;
            } else {
                reason = Reason.AMOUNTS_DIFFER;
            }
        }
        return new Line(window.checkpoint(), window.from(), window.asOf(), account, null, source.debit(),
                source.credit(), source.balance(), ledger.debit(), ledger.credit(), ledger.balance(), ledger.other(),
                difference, equal ? LineStatus.MATCHED : LineStatus.MISMATCHED, reason);
    }

    private static Line unverifiable(Window window, String account, String ledger, Amounts source, Reason reason) {
        return new Line(window.checkpoint(), window.from(), window.asOf(), account, ledger, source.debit(),
                source.credit(), source.balance(), null, null, null, null, null, LineStatus.UNVERIFIABLE, reason);
    }

    /** Debits and credits are null on a {@code STATED_CLOSING} line, which compares balances only. */
    private record Amounts(Long debit, Long credit, long balance, long other) {}

    /**
     * One side's amounts for one account: an opening balance split into debits and credits, daily moves
     * and, for the ledger, daily net amounts that the import did not post. Cumulative maps make each
     * checkpoint a lookup.
     */
    private static final class Side {
        private long openingDebit;
        private long openingCredit;
        private final TreeMap<LocalDate, long[]> moves = new TreeMap<>();
        private final TreeMap<LocalDate, Long> other = new TreeMap<>();
        private NavigableMap<LocalDate, long[]> cumulativeMoves;
        private NavigableMap<LocalDate, Long> cumulativeOther;

        void addOpening(long balance) {
            if (balance > 0) {
                openingDebit = Math.addExact(openingDebit, balance);
            } else {
                openingCredit = Math.addExact(openingCredit, Math.negateExact(balance));
            }
        }

        void addMove(LocalDate date, long debit, long credit) {
            long[] day = moves.computeIfAbsent(date, key -> new long[2]);
            day[0] = Math.addExact(day[0], debit);
            day[1] = Math.addExact(day[1], credit);
            cumulativeMoves = null;
        }

        void addOther(LocalDate date, long net) {
            other.merge(date, net, Math::addExact);
            cumulativeOther = null;
        }

        /**
         * @param openingJournal for the ledger: the import's opening journal on the opening date, which
         *     belongs to the OPENING line and not to the first window's moves; null for the source
         * @param stated the stated closing balance, for a {@code STATED_CLOSING} line of the source
         */
        Amounts amounts(Window window, LocalDate openingDate, long[] openingJournal, Long stated) {
            long[] journal = openingJournal == null ? new long[2] : openingJournal;
            long[] before = movesThrough(openingDate.minusDays(1));
            long otherBefore = otherThrough(openingDate.minusDays(1));
            if (window.checkpoint() == Checkpoint.OPENING) {
                if (openingJournal == null) {
                    long debit = Math.addExact(openingDebit, before[0]);
                    long credit = Math.addExact(openingCredit, before[1]);
                    return new Amounts(debit, credit, Math.subtractExact(debit, credit), otherBefore);
                }
                long debit = Math.addExact(before[0], journal[0]);
                long credit = Math.addExact(before[1], journal[1]);
                return new Amounts(debit, credit, Math.subtractExact(debit, credit), otherBefore);
            }
            long[] through = movesThrough(window.asOf());
            long balance = Math.subtractExact(
                    Math.addExact(openingDebit, through[0]), Math.addExact(openingCredit, through[1]));
            long otherThrough = otherThrough(window.asOf());
            if (window.checkpoint() == Checkpoint.STATED_CLOSING) {
                return new Amounts(null, null, stated == null ? balance : stated, otherThrough);
            }
            long[] upTo = movesThrough(window.from().minusDays(1));
            long debit = Math.subtractExact(through[0], upTo[0]);
            long credit = Math.subtractExact(through[1], upTo[1]);
            if (!window.from().isAfter(openingDate)) {
                debit = Math.subtractExact(debit, journal[0]);
                credit = Math.subtractExact(credit, journal[1]);
            }
            return new Amounts(debit, credit, balance, otherThrough);
        }

        private long[] movesThrough(LocalDate date) {
            if (cumulativeMoves == null) {
                cumulativeMoves = new TreeMap<>();
                long debit = 0;
                long credit = 0;
                for (Map.Entry<LocalDate, long[]> day : moves.entrySet()) {
                    debit = Math.addExact(debit, day.getValue()[0]);
                    credit = Math.addExact(credit, day.getValue()[1]);
                    cumulativeMoves.put(day.getKey(), new long[] {debit, credit});
                }
            }
            Map.Entry<LocalDate, long[]> entry = cumulativeMoves.floorEntry(date);
            return entry == null ? new long[2] : entry.getValue();
        }

        private long otherThrough(LocalDate date) {
            if (cumulativeOther == null) {
                cumulativeOther = new TreeMap<>();
                long total = 0;
                for (Map.Entry<LocalDate, Long> day : other.entrySet()) {
                    total = Math.addExact(total, day.getValue());
                    cumulativeOther.put(day.getKey(), total);
                }
            }
            Map.Entry<LocalDate, Long> entry = cumulativeOther.floorEntry(date);
            return entry == null ? 0 : entry.getValue();
        }
    }
}
