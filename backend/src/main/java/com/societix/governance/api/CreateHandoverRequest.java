package com.societix.governance.api;

import com.societix.governance.domain.CommitteeHandover;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Starts a handover to the elected incoming committee. {@code signatoryPlan} lists the bank accounts
 * whose signatories change at transfer, each with its complete new signatory set.
 */
public record CreateHandoverRequest(
        @NotNull LocalDate electedOn,
        @NotEmpty @Size(max = 50) List<@Valid @NotNull SeatBody> incomingSeats,
        @Size(max = 50) List<@Valid @NotNull SignatoryPlanBody> signatoryPlan) {

    public record SignatoryPlanBody(
            @NotNull UUID bankAccountId, @NotEmpty @Size(max = 10) Set<@NotNull UUID> signatoryMembershipIds) {

        CommitteeHandover.SignatoryPlan toPlan() {
            return new CommitteeHandover.SignatoryPlan(bankAccountId, signatoryMembershipIds);
        }
    }
}
