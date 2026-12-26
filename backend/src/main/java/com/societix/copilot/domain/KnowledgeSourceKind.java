package com.societix.copilot.domain;

import com.societix.platform.identity.domain.Role;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The corpus kinds of the knowledge index (AI-05). Each kind names the record that owns it and the roles
 * that may read it; only kinds whose owning store exists today are indexed. A kind whose store does not
 * exist yet has no readers, so its rows stay out of search until that store wires its authorization.
 */
public enum KnowledgeSourceKind {
    /** Societix-authored how-to articles, written by platform migrations; shared by every society. */
    HELP(true, EnumSet.complementOf(EnumSet.of(Role.PLATFORM_ADMIN))),
    /**
     * Ledger summaries over transactions and entries (SOC-100); invoices follow in SOC-101. Read by the
     * financial statement readers of {@code FinancialStatementController}.
     */
    LEDGER(true, EnumSet.of(Role.TREASURER, Role.SECRETARY, Role.AUDITOR, Role.ACCOUNTANT)),
    /** Bylaws from the document repository; waits on SOC-165. */
    BYLAW(false, EnumSet.noneOf(Role.class)),
    /** Society notices; waits on SOC-166. */
    NOTICE(false, EnumSet.noneOf(Role.class)),
    /** Minutes of meetings; waits on SOC-168. */
    MOM(false, EnumSet.noneOf(Role.class)),
    /** Vendor quotations; waits on SOC-115. */
    QUOTE(false, EnumSet.noneOf(Role.class));

    private final boolean indexed;
    private final Set<Role> readers;

    KnowledgeSourceKind(boolean indexed, Set<Role> readers) {
        this.indexed = indexed;
        this.readers = Set.copyOf(readers);
    }

    /** The roles that may read sources of this kind. */
    public Set<Role> readers() {
        return readers;
    }

    /** The indexed kinds that a caller holding any of {@code roles} may read. */
    public static List<KnowledgeSourceKind> readableBy(Collection<Role> roles) {
        return EnumSet.allOf(KnowledgeSourceKind.class).stream()
                .filter(KnowledgeSourceKind::indexed)
                .filter(kind -> roles.stream().anyMatch(kind.readers::contains))
                .toList();
    }

    /** Whether sources of this kind can be indexed today. */
    public boolean indexed() {
        return indexed;
    }

    /** Whether sources of this kind belong to one society (every kind except {@link #HELP}). */
    public boolean societyOwned() {
        return this != HELP;
    }
}
