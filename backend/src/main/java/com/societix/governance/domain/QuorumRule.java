package com.societix.governance.domain;

/** How a frozen roll's quorum was set (SOC-161). */
public enum QuorumRule {
    /**
     * Two thirds of the roll's total weight, rounded up, but never more than 20: the general body
     * quorum in the Maharashtra model bye-laws.
     */
    MAHARASHTRA_DEFAULT,
    /** The number the Secretary set for the meeting before its notice was issued. */
    SET_BY_SECRETARY;

    /** The default quorum for a roll of this total weight. */
    public static int maharashtraDefault(int totalWeight) {
        return Math.min((2 * totalWeight + 2) / 3, 20);
    }
}
