package com.societix.governance.domain;

import com.societix.platform.identity.domain.Role;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;

/**
 * Who may read the documents in a folder (SOC-165). Readers are decided from the caller's roles:
 *
 * <ul>
 *   <li>{@link #ALL_MEMBERS}: every approved resident member, owners and tenants alike, the committee
 *       and the auditor.
 *   <li>{@link #OWNERS}: members holding the {@code OWNER} role, the committee and the auditor.
 *   <li>{@link #COMMITTEE}: the managing committee only ({@code SECRETARY}, {@code TREASURER},
 *       {@code COMMITTEE_MEMBER}).
 *   <li>{@link #AUDITOR}: the auditor and the committee.
 * </ul>
 *
 * Guards and staff ({@code FACILITY_MANAGER}, {@code ACCOUNTANT}) read no folder.
 */
public enum FolderVisibility {
    ALL_MEMBERS,
    OWNERS,
    COMMITTEE,
    AUDITOR;

    /** The visibilities whose folders a caller holding {@code roles} may read; empty for none. */
    public static Set<FolderVisibility> readableBy(Collection<Role> roles) {
        if (roles.stream().anyMatch(Role::isCommitteeRole)) {
            return EnumSet.allOf(FolderVisibility.class);
        }
        EnumSet<FolderVisibility> readable = EnumSet.noneOf(FolderVisibility.class);
        if (roles.contains(Role.AUDITOR)) {
            readable.addAll(EnumSet.of(ALL_MEMBERS, OWNERS, AUDITOR));
        }
        if (roles.contains(Role.OWNER)) {
            readable.addAll(EnumSet.of(ALL_MEMBERS, OWNERS));
        }
        if (roles.contains(Role.TENANT)) {
            readable.add(ALL_MEMBERS);
        }
        return readable;
    }
}
