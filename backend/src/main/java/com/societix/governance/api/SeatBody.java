package com.societix.governance.api;

import com.societix.governance.domain.CommitteeTerm;
import com.societix.platform.identity.domain.Role;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/** One committee seat: a membership and a committee role (SECRETARY, TREASURER or COMMITTEE_MEMBER). */
public record SeatBody(@NotNull UUID membershipId, @NotNull Role role, @Size(max = 80) String postTitle) {

    CommitteeTerm.Seat toSeat() {
        String title = postTitle == null || postTitle.isBlank() ? null : postTitle.strip();
        return new CommitteeTerm.Seat(membershipId, role, title);
    }

    static SeatBody from(CommitteeTerm.Seat seat) {
        return new SeatBody(seat.membershipId(), seat.role(), seat.postTitle());
    }
}
