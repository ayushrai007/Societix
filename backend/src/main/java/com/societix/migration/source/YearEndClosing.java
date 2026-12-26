package com.societix.migration.source;

import java.util.Locale;
import java.util.Set;

/**
 * Recognises a source's year-end closing entries (SOC-200, decided 2026-12-26). Such an entry moves the
 * year's income and expenditure to a surplus or reserve ledger. Societix's own period close does that
 * job and derives the retained surplus from the ledger (R5.4), so these vouchers are listed in the import
 * report and never posted.
 *
 * <p>Tally has no flag of its own for a closing entry: societies record it under a voucher type they
 * create for it, usually under the Journal base type. A voucher is a closing entry when its voucher type
 * name, ignoring case, spaces, hyphens and underscores, is one of {@link #VOUCHER_TYPES}. A ledger sheet
 * may also mark it in an optional {@code Year End Closing} column.
 */
public final class YearEndClosing {

    /** Voucher type names, normalised as {@link #normalise} does. */
    public static final Set<String> VOUCHER_TYPES = Set.of(
            "closing entry",
            "closing entries",
            "closing journal",
            "year end closing",
            "year end closing entry",
            "year end closing entries",
            "year end closing journal",
            "year end journal");

    private YearEndClosing() {}

    /** True when the voucher type name is one used for year-end closing entries. */
    public static boolean isClosingType(String voucherType) {
        return voucherType != null && VOUCHER_TYPES.contains(normalise(voucherType));
    }

    static String normalise(String text) {
        return text.strip().toLowerCase(Locale.ROOT).replaceAll("[-_]", " ").replaceAll("\\s+", " ");
    }
}
