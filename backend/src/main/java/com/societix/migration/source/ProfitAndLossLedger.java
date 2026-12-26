package com.societix.migration.source;

import java.util.Locale;
import java.util.Set;

/**
 * Recognises the source ledger that carries the society's accumulated surplus or deficit (SOC-200, decided
 * 2026-12-26). Tally starts each financial year with income and expenditure ledgers at zero and carries the
 * earlier years' net result in this one ledger, so a later per-year file's opening balances are compared with
 * the earlier years' surplus through it.
 *
 * <p>Tally creates it as the reserved ledger {@code Profit & Loss A/c}; societies often rename it
 * {@code Income & Expenditure A/c}, and Tally keeps the reserved name in the ledger's {@code RESERVEDNAME}
 * attribute. A ledger is the Profit &amp; Loss ledger when its {@code RESERVEDNAME}, or else its name,
 * ignoring case, punctuation, {@code &} written as {@code and}, and a trailing {@code A/c} or
 * {@code Account}, is {@code Profit and Loss} or {@code Income and Expenditure}. A ledger sheet states no
 * opening balances, so it has none.
 */
public final class ProfitAndLossLedger {

    /** Names, normalised as {@link #normalise} does. */
    static final Set<String> NAMES = Set.of("profitandloss", "incomeandexpenditure");

    private ProfitAndLossLedger() {}

    /**
     * @param name the ledger's name
     * @param reservedName Tally's {@code RESERVEDNAME} attribute, or null
     */
    public static boolean is(String name, String reservedName) {
        if (reservedName != null && !reservedName.isBlank()) {
            return NAMES.contains(normalise(reservedName));
        }
        return name != null && NAMES.contains(normalise(name));
    }

    static String normalise(String text) {
        String letters = text.toLowerCase(Locale.ROOT).replace("&", " and ").replaceAll("[^a-z]", "");
        for (String suffix : new String[] {"account", "ac"}) {
            if (letters.endsWith(suffix) && letters.length() > suffix.length()) {
                return letters.substring(0, letters.length() - suffix.length());
            }
        }
        return letters;
    }
}
