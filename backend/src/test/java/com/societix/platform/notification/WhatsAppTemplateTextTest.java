package com.societix.platform.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** SOC-160 unit coverage: WhatsApp template parameters are single-line and within the length cap. */
class WhatsAppTemplateTextTest {

    @Test
    void newlinesTabsAndRepeatedSpacesBecomeSingleSpaces() {
        assertThat(WhatsAppTemplateText.body("Venue:\tClubhouse\r\n\nAgenda:     1. Accounts end  "))
                .isEqualTo("Venue: Clubhouse Agenda: 1. Accounts end");
    }

    @Test
    void shortSingleLineTextIsUnchanged() {
        assertThat(WhatsAppTemplateText.title("Notice of AGM")).isEqualTo("Notice of AGM");
    }

    @Test
    void bodyIsCappedAtTheBodyLimitWithAnEllipsis() {
        String capped = WhatsAppTemplateText.body("a".repeat(1000));

        assertThat(capped.codePointCount(0, capped.length())).isEqualTo(WhatsAppTemplateText.BODY_MAX_CHARS);
        assertThat(capped).endsWith("…").doesNotContain("\n");
    }

    @Test
    void titleIsCappedAtTheTitleLimit() {
        String capped = WhatsAppTemplateText.title("Notice ".repeat(50));

        assertThat(capped.codePointCount(0, capped.length())).isLessThanOrEqualTo(WhatsAppTemplateText.TITLE_MAX_CHARS);
        assertThat(capped).endsWith("…");
    }

    @Test
    void bothParametersFitInMetasWholeBodyLimitWithRoomForTemplateText() {
        assertThat(WhatsAppTemplateText.TITLE_MAX_CHARS + WhatsAppTemplateText.BODY_MAX_CHARS).isLessThan(1024);
    }

    @Test
    void cutNeverSplitsASurrogatePair() {
        String capped = WhatsAppTemplateText.parameter("😀".repeat(10), 4);

        assertThat(capped).isEqualTo("😀😀😀…");
    }

    @Test
    void tooSmallLimitIsRejected() {
        assertThatThrownBy(() -> WhatsAppTemplateText.parameter("x", 1)).isInstanceOf(IllegalArgumentException.class);
    }
}
