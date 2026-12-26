package com.societix.copilot.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** SOC-181: model text with a number that is in none of its sources is caught. */
class NumberGuardTest {

    @Test
    void numbersFromTheSourcesOrTheQuestionAreGrounded() {
        assertThat(NumberGuard.ungrounded("Approve within 7 days [1].",
                List.of("A request waits 7 days before it expires.", "How long?"))).isEmpty();
        assertThat(NumberGuard.ungrounded("The total was 1,000.50.", List.of("total 1000.5"))).isEmpty();
        assertThat(NumberGuard.ungrounded("Due on day 05.", List.of("day 5"))).isEmpty();
    }

    @Test
    void anInventedNumberIsCaughtWhateverItsFormat() {
        assertThat(NumberGuard.ungrounded("Your balance is Rs 4,52,000 [1].", List.of("Open the ledger screen.")))
                .containsExactly("452000");
        assertThat(NumberGuard.ungrounded("About 12.5% more.", List.of("12 or 5"))).containsExactly("12.5");
    }

    @Test
    void listAndSourceMarkersAreNotFigures() {
        String text = """
                1. Open Members [1].
                2) Tap Approve [2].""";
        assertThat(NumberGuard.ungrounded(text, List.of("Open Members", "Tap Approve"))).isEmpty();
        assertThat(NumberGuard.ungrounded("Step 3 of the guide", List.of("guide"))).containsExactly("3");
    }
}
