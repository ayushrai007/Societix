package com.societix.governance.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

/** SOC-168: the minutes PDF parses, carries the text, and renders the same bytes for the same minutes. */
class MinutesPdfTest {

    private static final Instant CONFIRMED_AT = Instant.parse("2026-11-20T10:15:30Z");

    @Test
    void rendersAParseablePdfWithTheHeadingDetailsBodyAndFooter() throws Exception {
        byte[] pdf = MinutesPdf.render(content("1. The accounts for 2025-26 were adopted.\n\n2. Elections were held."));

        assertThat(new String(pdf, 0, 5, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        try (PDDocument document = Loader.loadPDF(pdf)) {
            assertThat(document.getNumberOfPages()).isOne();
            assertThat(document.getDocumentInformation().getTitle()).isEqualTo("Minutes of the Annual General Meeting: AGM 2026");
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains("Minutes of the Annual General Meeting: AGM 2026", "Held on 30 September 2026",
                    "1. The accounts for 2025-26 were adopted.", "2. Elections were held.", "Text SHA-256 abc",
                    "Page 1 of 1");
        }
    }

    @Test
    void theSameMinutesAlwaysRenderTheSameBytes() {
        assertThat(MinutesPdf.render(content("Same text"))).isEqualTo(MinutesPdf.render(content("Same text")));
        assertThat(MinutesPdf.render(content("Same text"))).isNotEqualTo(MinutesPdf.render(content("Other text")));
    }

    @Test
    void longTextWrapsOverPagesAndUnprintableCharactersBecomeQuestionMarks() throws Exception {
        String paragraph = "The committee discussed the repair of the water tank and the lift. ".repeat(40);
        String body = (paragraph + "\n\n").repeat(6) + "Amount: \u20b9 5,000 \u0928\u092e\u0938\u094d\u0924\u0947 "
                + "x".repeat(300);
        try (PDDocument document = Loader.loadPDF(MinutesPdf.render(content(body)))) {
            assertThat(document.getNumberOfPages()).isGreaterThan(1);
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains("Amount: ? 5,000 ?????", "Page 2 of " + document.getNumberOfPages());
            assertThat(text).doesNotContain("\u20b9");
        }
    }

    private static MinutesPdf.Content content(String body) {
        return new MinutesPdf.Content("Minutes of the Annual General Meeting: AGM 2026",
                List.of("Held on 30 September 2026 at 6:00 PM, Clubhouse", "Confirmed at the Extraordinary General Meeting"),
                body, "Text SHA-256 abc", CONFIRMED_AT);
    }
}
