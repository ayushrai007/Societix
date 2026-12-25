package com.societix.platform.identity.api;

import java.util.List;

/**
 * A unit's current owners as one page, with the allocation's {@code version} that
 * {@code PUT /units/{id}/owners/shares} takes as {@code expectedVersion} (SOC-17, SOC-50).
 */
public record UnitOwnersResponse(List<UnitOwnerResponse> items, String nextCursor, long version) {

    public UnitOwnersResponse {
        items = List.copyOf(items);
    }
}
