package com.societix.governance.api;

import com.societix.governance.domain.CommitteeTerm;
import com.societix.platform.identity.domain.Role;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/** One committee seat: a membership and a committee role (SECRETARY, TREASURER or COMMITTEE_MEMBER). */
public record SeatBody(@NotNull UUID membershipId, @NotNull Role role) {

    CommitteeTerm.Seat toSeat() {
        return new CommitteeTerm.Seat(membershipId, role);
    }

    static SeatBody from(CommitteeTerm.Seat seat) {
        return new SeatBody(seat.membershipId(), seat.role());
    }
}
