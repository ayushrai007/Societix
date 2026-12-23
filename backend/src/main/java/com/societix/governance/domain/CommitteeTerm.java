package com.societix.governance.domain;

import com.societix.platform.identity.domain.Role;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** One managing committee of a society: who sat on it, in which role, and from when to when. */
public record CommitteeTerm(
        UUID id,
        CommitteeTermStatus status,
        LocalDate electedOn,
        LocalDate startsOn,
        LocalDate endsOn,
        UUID recordedByMembershipId,
        Instant createdAt,
        List<Seat> seats) {

    public CommitteeTerm {
        seats = List.copyOf(seats);
    }

    /** One committee role held by one membership. A member may hold several seats. */
    public record Seat(UUID membershipId, Role role) {}

    public boolean seats(UUID membershipId) {
        return seats.stream().anyMatch(seat -> seat.membershipId().equals(membershipId));
    }

    public boolean seats(UUID membershipId, Role role) {
        return seats.contains(new Seat(membershipId, role));
    }

    /** Each member's committee roles in this term. */
    public Map<UUID, Set<Role>> rolesByMember() {
        return seats.stream()
                .collect(Collectors.groupingBy(Seat::membershipId, Collectors.mapping(Seat::role, Collectors.toUnmodifiableSet())));
    }
}
