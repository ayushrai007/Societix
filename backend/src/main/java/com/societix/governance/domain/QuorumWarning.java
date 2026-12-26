package com.societix.governance.domain;

import java.util.ArrayList;
import java.util.List;

/**
 * A warning about a meeting's voting set-up that the Secretary should see before issuing the notice
 * (SOC-161). It never blocks the set-up: the Secretary decides.
 */
public record QuorumWarning(String code, String message) {

    static final QuorumWarning WIDER_THAN_MEMBERS = new QuorumWarning(
            "POOL_WIDER_THAN_MEMBERS",
            "Tenants and family members are not members of the society under the Maharashtra Co-operative "
                    + "Societies Act, so counting them at a general meeting or committee election can be challenged.");

    /**
     * The warnings for this pool at this kind of meeting. Every meeting type is binding (an AGM, an EGM
     * or a committee election), so the one warning is for a pool that includes tenants and family.
     * General polls (SOC-167) are not meetings and get none.
     */
    public static List<QuorumWarning> forPool(MeetingType type, VoterPool pool) {
        List<QuorumWarning> warnings = new ArrayList<>();
        if (type.binding() && pool.includesTenants()) {
            warnings.add(WIDER_THAN_MEMBERS);
        }
        return List.copyOf(warnings);
    }
}
