package com.societix.platform.identity.api;

import com.societix.platform.identity.domain.MembershipStatus;
import com.societix.platform.identity.domain.Role;
import java.util.UUID;

/** Optional filters for the Secretary's member list (SOC-142). {@code text} matches a unit label. */
public record MemberListFilter(MembershipStatus status, Role role, UUID unitId, String text) {}
