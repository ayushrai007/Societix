package com.societix.migration.imports;

import com.societix.migration.imports.OpeningLine.Basis;
import com.societix.treasury.posting.HistoryLedgerReads.AccountPosition;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Rule 3 for a later file of a multi-file history (SOC-200, decided 2026-12-26): how its opening balances are
 * compared with the ledger on its opening date. Pure arithmetic on what the service read: no database.
 *
 * <ul>
 *   <li>A balance-sheet account ({@code ASSET}, {@code LIABILITY}, {@code EQUITY}) against its ledger balance
 *       from every entry before the opening date.
 *   <li>An {@code INCOME} or {@code EXPENSE} account against its movement from 1 April of the opening date's
 *       financial year: Tally restarts these ledgers at zero each year, while Societix keeps them running.
 *   <li>The surplus account (the account that the source's Profit &amp; Loss ledger is mapped to) against its
 *       ledger balance plus the earlier years' net balance of every income and expense account, which is what
 *       Tally carries in that ledger.
 * </ul>
 *
 * <p>The three bases move amounts between the income and expense accounts and the surplus account only, so the
 * compared amounts still balance whenever the ledger does.
 */
final class LaterFileOpening {

    private LaterFileOpening() {}

    /** The income and expense accounts' net balance from entries before the year start, debit positive. */
    static long earlierYearsNet(Collection<AccountPosition> positions) {
        long net = 0;
        for (AccountPosition position : positions) {
            if (position.incomeOrExpense()) {
                net = Math.addExact(net, position.balanceBeforeYearStartMinor());
            }
        }
        return net;
    }

    /**
     * Per account, the ledger amount that the opening balance is compared with.
     *
     * @param surplusAccount the account the Profit &amp; Loss ledger is mapped to, or null when there is none
     */
    static Map<String, Compared> ledgerAmounts(Collection<AccountPosition> positions, String surplusAccount) {
        long earlierNet = earlierYearsNet(positions);
        Map<String, Compared> amounts = new HashMap<>();
        for (AccountPosition position : positions) {
            String code = position.accountCode();
            if (code.equals(surplusAccount)) {
                amounts.put(code, new Compared(Basis.BALANCE_WITH_EARLIER_YEARS_NET,
                        Math.addExact(position.balanceBeforeMinor(), earlierNet)));
            } else if (position.incomeOrExpense()) {
                amounts.put(code, new Compared(Basis.MOVEMENT_SINCE_YEAR_START,
                        Math.subtractExact(position.balanceBeforeMinor(), position.balanceBeforeYearStartMinor())));
            } else {
                amounts.put(code, new Compared(Basis.BALANCE, position.balanceBeforeMinor()));
            }
        }
        if (surplusAccount != null && !amounts.containsKey(surplusAccount)) {
            amounts.put(surplusAccount, new Compared(Basis.BALANCE_WITH_EARLIER_YEARS_NET, earlierNet));
        }
        return amounts;
    }

    /**
     * Every account with a source or a ledger amount gets a line, so nothing is hidden.
     *
     * @param sourceByAccount the file's opening balances summed per mapped account
     */
    static List<OpeningLine> compare(
            Map<String, Long> sourceByAccount, Collection<AccountPosition> positions, String surplusAccount) {
        Map<String, Compared> ledger = ledgerAmounts(positions, surplusAccount);
        Set<String> accounts = new TreeSet<>();
        ledger.forEach((account, compared) -> {
            if (compared.amountMinor() != 0) {
                accounts.add(account);
            }
        });
        sourceByAccount.forEach((account, balance) -> {
            if (balance != 0) {
                accounts.add(account);
            }
        });
        List<OpeningLine> lines = new ArrayList<>();
        for (String account : accounts) {
            long source = sourceByAccount.getOrDefault(account, 0L);
            Compared compared = ledger.get(account);
            Basis basis = compared == null ? Basis.BALANCE : compared.basis();
            long amount = compared == null ? 0 : compared.amountMinor();
            lines.add(new OpeningLine(account, basis, source, amount, Math.subtractExact(amount, source)));
        }
        return lines;
    }

    /**
     * Per account, what the ledger holds before the opening date beyond the amount the opening balance was
     * compared with: the earlier years' balance of an income or expense account, and the negated earlier years'
     * net of the surplus account. Verification (SOC-202) adds it to the source's opening balance, so that the
     * source's running balances line up with the ledger's. Accounts with nothing carried are left out.
     */
    static Map<String, Long> carried(Collection<AccountPosition> positions, String surplusAccount) {
        Map<String, Compared> ledger = ledgerAmounts(positions, surplusAccount);
        Map<String, Long> carried = new HashMap<>();
        Map<String, Long> raw = new HashMap<>();
        positions.forEach(position -> raw.put(position.accountCode(), position.balanceBeforeMinor()));
        ledger.forEach((account, compared) -> {
            long difference = Math.subtractExact(raw.getOrDefault(account, 0L), compared.amountMinor());
            if (difference != 0) {
                carried.put(account, difference);
            }
        });
        return carried;
    }

    record Compared(Basis basis, long amountMinor) {}
}
