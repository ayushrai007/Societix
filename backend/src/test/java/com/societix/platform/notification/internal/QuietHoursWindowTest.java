package com.societix.platform.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

/** SOC-33: when a society's quiet window ends, in the society's own time zone. */
class QuietHoursWindowTest {

    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");
    private final QuietHours.Window overnight =
            new QuietHours.Window(KOLKATA, LocalTime.of(22, 0), LocalTime.of(7, 0));

    @Test
    void lateEveningWaitsUntilSevenTheNextMorning() {
        // 23:30 IST on 20 Dec is 18:00 UTC.
        assertThat(overnight.endIfInside(Instant.parse("2026-12-20T18:00:00Z")))
                .contains(Instant.parse("2026-12-21T01:30:00Z"));
    }

    @Test
    void earlyMorningWaitsUntilSevenTheSameMorning() {
        // 03:00 IST on 21 Dec.
        assertThat(overnight.endIfInside(Instant.parse("2026-12-20T21:30:00Z")))
                .contains(Instant.parse("2026-12-21T01:30:00Z"));
    }

    @Test
    void theWindowIncludesItsStartAndExcludesItsEnd() {
        assertThat(overnight.endIfInside(Instant.parse("2026-12-20T16:30:00Z"))).isPresent(); // 22:00 IST
        assertThat(overnight.endIfInside(Instant.parse("2026-12-21T01:30:00Z"))).isEmpty(); // 07:00 IST
    }

    @Test
    void daytimeIsOutsideQuietHours() {
        assertThat(overnight.endIfInside(Instant.parse("2026-12-20T06:30:00Z"))).isEmpty(); // 12:00 IST
    }

    @Test
    void aWindowWithinOneDayWorksToo() {
        QuietHours.Window afternoon = new QuietHours.Window(KOLKATA, LocalTime.of(13, 0), LocalTime.of(15, 0));
        assertThat(afternoon.endIfInside(Instant.parse("2026-12-20T08:30:00Z"))) // 14:00 IST
                .contains(Instant.parse("2026-12-20T09:30:00Z"));
        assertThat(afternoon.endIfInside(Instant.parse("2026-12-20T10:30:00Z"))).isEmpty(); // 16:00 IST
    }

    @Test
    void aSocietyElsewhereUsesItsOwnZone() {
        QuietHours.Window london = new QuietHours.Window(ZoneId.of("Europe/London"), LocalTime.of(22, 0), LocalTime.of(7, 0));
        // 23:30 IST is 18:00 in London in winter: not quiet there.
        assertThat(london.endIfInside(Instant.parse("2026-12-20T18:00:00Z"))).isEmpty();
    }
}
