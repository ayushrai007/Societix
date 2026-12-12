package com.societix.platform.identity.access;

import com.societix.platform.identity.domain.Role;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** The membership role changes one committee access transfer made. */
public record CommitteeAccessTransfer(List<RoleChange> changes) {

    public CommitteeAccessTransfer {
        changes = List.copyOf(changes);
    }

    /** One membership's roles before and after the transfer. */
    public record RoleChange(UUID membershipId, Set<Role> rolesBefore, Set<Role> rolesAfter) {

        public RoleChange {
            rolesBefore = Set.copyOf(rolesBefore);
            rolesAfter = Set.copyOf(rolesAfter);
        }
    }
}
