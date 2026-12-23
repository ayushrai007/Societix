package com.societix.governance.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;

/** The society's sitting committee, recorded once before its first handover. */
public record RecordCommitteeTermRequest(
        LocalDate electedOn, @NotNull LocalDate startsOn, @NotEmpty @Size(max = 50) List<@Valid @NotNull SeatBody> seats) {}
