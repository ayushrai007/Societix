package com.societix.governance.api;

import com.societix.governance.domain.CommitteeTerm;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record CommitteeTermResponse(
        UUID id,
        String status,
        LocalDate electedOn,
        LocalDate startsOn,
        LocalDate endsOn,
        UUID recordedByMembershipId,
        Instant createdAt,
        List<SeatBody> seats) {

    static CommitteeTermResponse from(CommitteeTerm term) {
        return new CommitteeTermResponse(
                term.id(),
                term.status().name(),
                term.electedOn(),
                term.startsOn(),
                term.endsOn(),
                term.recordedByMembershipId(),
                term.createdAt(),
                term.seats().stream().map(SeatBody::from).toList());
    }
}
