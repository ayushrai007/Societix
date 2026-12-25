package com.societix.governance.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The sitting committee for every member (SOC-169): each seat with its post title, and who covers a
 * seat today. Leave reasons are left out; the committee reads them from {@code /committee/delegations}.
 * With no committee recorded, {@code termId} is null and both lists are empty.
 */
public record CommitteeRosterResponse(UUID termId, LocalDate startsOn, List<Seat> seats, List<Cover> coverToday) {

    public record Seat(UUID membershipId, String role, String postTitle) {}

    public record Cover(UUID delegatorMembershipId, UUID delegateMembershipId, String role, LocalDate endsOn) {}
}
