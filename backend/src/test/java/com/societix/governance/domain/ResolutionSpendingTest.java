package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The digest that pins a capex resolution's opening balances in the audit chain (SOC-163). */
class ResolutionSpendingTest {

    private static final UUID RESOLUTION = UUID.fromString("00000000-0000-0000-0000-000000000163");
    private static final Instant READ = Instant.parse("2027-01-02T10:00:00.123456Z");
    private static final ResolutionSpending.Line SINKING =
            new ResolutionSpending.Line(7, "3100", "Sinking Fund", 60_000, 100_000, READ);
    private static final ResolutionSpending.Line REPAIR =
            new ResolutionSpending.Line(8, "3200", "Repair & Maintenance Fund", 20_000, 30_000, READ);

    @Test
    void theDigestIsTheSameWhateverOrderTheLinesComeIn() {
        assertThat(new ResolutionSpending(80_000, List.of(REPAIR, SINKING)).digest(RESOLUTION))
                .isEqualTo(new ResolutionSpending(80_000, List.of(SINKING, REPAIR)).digest(RESOLUTION));
        assertThat(new ResolutionSpending(80_000, List.of(REPAIR, SINKING)).lines()).containsExactly(SINKING, REPAIR);
    }

    @Test
    void theDigestCoversEveryAmountBalanceAndReadTime() {
        ResolutionSpending frozen = new ResolutionSpending(80_000, List.of(SINKING, REPAIR));
        for (ResolutionSpending changed : List.of(
                new ResolutionSpending(80_001, List.of(SINKING, REPAIR)),
                new ResolutionSpending(80_000, List.of(new ResolutionSpending.Line(7, "3100", "Sinking Fund", 60_000,
                        100_001, READ), REPAIR)),
                new ResolutionSpending(80_000, List.of(new ResolutionSpending.Line(7, "3100", "Sinking Fund", 60_001,
                        100_000, READ), REPAIR)),
                new ResolutionSpending(80_000, List.of(new ResolutionSpending.Line(7, "3100", "Sinking Fund", 60_000,
                        100_000, READ.plusNanos(1_000)), REPAIR)))) {
            assertThat(changed.digest(RESOLUTION)).isNotEqualTo(frozen.digest(RESOLUTION));
        }
        assertThat(frozen.digest(UUID.randomUUID())).isNotEqualTo(frozen.digest(RESOLUTION));
        assertThat(frozen.auditOperationId(RESOLUTION)).isEqualTo(frozen.auditOperationId(RESOLUTION));
    }
}
