package com.societix.copilot.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** SOC-181 part 3 (AI-03): a ticket draft is suggested from the member's own words by fixed rules. */
class TicketDraftRulesTest {

    private static final List<String> CATEGORIES =
            List.of("MAINTENANCE", "SECURITY", "BILLING", "AMENITIES", "GOVERNANCE", "OTHER");

    @Test
    void theTitleIsTheFirstSentenceAndTheDescriptionTheQuestionWithItsSpacesTidied() {
        TicketDraftRules.Suggestion suggestion = TicketDraftRules.suggest(
                "  The kitchen tap is leaking.   Who fixes it?\n", CATEGORIES);
        assertThat(suggestion.title()).isEqualTo("The kitchen tap is leaking.");
        assertThat(suggestion.description()).isEqualTo("The kitchen tap is leaking. Who fixes it?");
        assertThat(suggestion.category()).isEqualTo("MAINTENANCE");
    }

    @Test
    void aLongFirstSentenceIsCutAtAWordWithinTheTitleLimit() {
        String question = "word ".repeat(60).strip();
        String title = TicketDraftRules.suggest(question, CATEGORIES).title();
        assertThat(title).hasSizeLessThanOrEqualTo(TicketDraftRules.MAX_TITLE_LENGTH).endsWith("word…");
        String unbroken = "x".repeat(300);
        assertThat(TicketDraftRules.suggest(unbroken, CATEGORIES).title()).hasSize(TicketDraftRules.MAX_TITLE_LENGTH);
    }

    @Test
    void categoriesComeFromWholeWordsInAFixedOrder() {
        assertThat(category("The guard at the gate was asleep")).isEqualTo("SECURITY");
        assertThat(category("My maintenance bill shows a penalty")).isEqualTo("BILLING");
        assertThat(category("The lift is broken")).isEqualTo("MAINTENANCE");
        assertThat(category("Can I book the clubhouse for Sunday?")).isEqualTo("AMENITIES");
        assertThat(category("When is the next AGM?")).isEqualTo("GOVERNANCE");
        assertThat(category("Who is our new neighbour?")).isEqualTo("OTHER");
        // A word inside another word does not count: "tap" in "tapestry", "bill" in "billboard".
        assertThat(category("The tapestry near the billboard")).isEqualTo("OTHER");
        // Security wins over maintenance when both are named: the safer queue.
        assertThat(category("The gate light is broken")).isEqualTo("SECURITY");
    }

    @Test
    void onlyTheHelpdesksOwnCategoriesAreSuggestedAndTheSuggestionNeverPrintsTheText() {
        assertThat(TicketDraftRules.suggest("The lift is broken", List.of("OTHER")).category()).isEqualTo("OTHER");
        assertThat(TicketDraftRules.suggest("The lift is broken", List.of("GENERAL")).category()).isEqualTo("GENERAL");
        assertThat(TicketDraftRules.suggest("Rohit's lift is broken", CATEGORIES).toString())
                .doesNotContain("Rohit").doesNotContain("lift");
    }

    private static String category(String question) {
        return TicketDraftRules.suggest(question, CATEGORIES).category();
    }
}
