package com.societix.governance.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

/**
 * SOC-168: the minutes PDF parses, carries exactly the text it was given in an embedded font, renders the
 * same bytes for the same minutes, and refuses text it cannot show rather than replacing it.
 */
class MinutesPdfTest {

    private static final Instant CONFIRMED_AT = Instant.parse("2026-11-20T10:15:30Z");
    private static final String HEADING = "Minutes of the Annual General Meeting: AGM 2026";
    private static final List<String> DETAILS =
            List.of("Held on 30 September 2026 at 6:00 PM, Clubhouse", "Confirmed at the Extraordinary General Meeting");
    private static final String FOOTER = "Text SHA-256 abc";

    /** Marathi: "The meeting approved the annual report. Shri Kshitij Deshmukh was appointed treasurer." */
    private static final String MARATHI =
            "सभेने वार्षिक अहवाल मंजूर केला.\nश्री. क्षितिज देशमुख यांची खजिनदार म्हणून नियुक्ती झाली.";

    @Test
    void rendersAParseablePdfWithTheHeadingDetailsBodyAndFooterInTheEmbeddedFont() throws Exception {
        byte[] pdf = MinutesPdf.render(content("1. The accounts for 2025-26 were adopted.\n\n2. Elections were held."));

        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        try (PDDocument document = Loader.loadPDF(pdf)) {
            assertThat(document.getNumberOfPages()).isOne();
            assertThat(document.getDocumentInformation().getTitle()).isEqualTo(HEADING);
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains(HEADING, "Held on 30 September 2026", "1. The accounts for 2025-26 were adopted.",
                    "2. Elections were held.", FOOTER, "Page 1 of 1");
            List<COSName> fonts = toList(document.getPage(0).getResources().getFontNames());
            assertThat(fonts).hasSize(1);
            PDFont font = document.getPage(0).getResources().getFont(fonts.get(0));
            assertThat(font.isEmbedded()).isTrue();
            assertThat(font.getName()).endsWith("+NotoSans-Regular");
        }
    }

    @Test
    void theSameMinutesAlwaysRenderTheSameBytes() {
        assertThat(MinutesPdf.render(content("Same text ₹ 5,000"))).isEqualTo(MinutesPdf.render(content("Same text ₹ 5,000")));
        assertThat(MinutesPdf.render(content("Same text"))).isNotEqualTo(MinutesPdf.render(content("Other text")));
    }

    // Review of #93: the confirmed PDF keeps the approved text, character for character.
    @Test
    void anEnglishParagraphWithTheRupeeSignAndAccentedNamesRoundTripsExactly() throws Exception {
        String body = """
                The members adopted the audited accounts for 2025–26 and fixed the maintenance charge at ₹ 3,250 \
                a month from 1 April, with a one-time sinking-fund levy of ₹12,000 per flat. Zoë D’Souza, \
                Renée Fernandes, José Álvarez, Łukasz Nowak, Søren Ægidius, Śrī Āśā Ṭhākur and Chloë Brontë \
                were elected to the committee; the office affirmed the “fixed” fee — ffi, ffl, fj — and the \
                1½% late-payment interest (€, £, ¥ and ₹ amounts are noted as received).

                - Résumé of the treasurer’s report: approved.
                - Naïve façade repairs: deferred to the café-side wing…""";
        assertThat(MinutesPdf.unsupported(body)).isEmpty();

        try (PDDocument document = Loader.loadPDF(MinutesPdf.render(content(body)))) {
            assertThat(document.getNumberOfPages()).isOne();
            String extracted = new PDFTextStripper().getText(document);
            assertThat(normalise(extracted)).isEqualTo(normalise(HEADING + "\n" + String.join("\n", DETAILS) + "\n"
                    + body + "\n" + FOOTER + "\nPage 1 of 1"));
        }
    }

    // Review of #93: a Marathi paragraph is never printed wrongly; it is named, with where it starts.
    @Test
    void aMarathiParagraphIsRefusedWithItsScriptAndFirstPositionNotReplaced() {
        String body = "1. The accounts were adopted.\r\n2. Notes: " + MARATHI;

        List<MinutesPdf.Unsupported> unsupported = MinutesPdf.unsupported(body);

        assertThat(unsupported).hasSize(1);
        MinutesPdf.Unsupported devanagari = unsupported.get(0);
        assertThat(devanagari.kind()).isEqualTo("Devanagari script");
        assertThat(devanagari.line()).isEqualTo(2);
        assertThat(devanagari.column()).isEqualTo(11);
        assertThat(devanagari.characters()).containsExactly((int) 'स', (int) 'भ', (int) 'े');
        assertThat(devanagari.describe())
                .isEqualTo("Devanagari script at line 2, column 11 (स U+0938, भ U+092D, U+0947)");
        assertThatThrownBy(() -> MinutesPdf.render(content(body)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Devanagari script at line 2, column 11");
        assertThatThrownBy(() -> MinutesPdf.render(new MinutesPdf.Content("Minutes: " + MARATHI.substring(0, 5),
                DETAILS, "Text", FOOTER, CONFIRMED_AT))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void everyOtherKindOfUnrenderableTextIsNamedInTheOrderItFirstOccurs() {
        String body = "Café ok\n"
                + "Cafe\u0301 decomposed\r"
                + "Party \uD83C\uDF89 and 会议 and مرحبا\n"
                + "Bell\u0007 and zero\u200Bwidth\n"
                + "The \uFB01nal o\uFB03ce\n"
                + "\tTabs and ₹ are fine";

        assertThat(MinutesPdf.unsupported(body).stream().map(MinutesPdf.Unsupported::describe))
                .containsExactly(
                        "combining mark at line 2, column 5 (U+0301)",
                        "character the PDF font lacks at line 3, column 7 (\uD83C\uDF89 U+1F389)",
                        "Han script at line 3, column 13 (会 U+4F1A, 议 U+8BAE)",
                        "Arabic script at line 3, column 20 (م U+0645, ر U+0631, ح U+062D)",
                        "control character at line 4, column 5 (U+0007)",
                        "invisible formatting character at line 4, column 15 (U+200B)",
                        "ligature character at line 5, column 5 (\uFB01 U+FB01, \uFB03 U+FB03)");
        assertThat(MinutesPdf.unsupported("\tTabs, line\r\nbreaks and ₹ are fine\n")).isEmpty();
    }

    // Every character the check lets through is drawn from the font and extracted as itself.
    @Test
    void everyCharacterTheCheckAllowsComesBackOutOfThePdfUnchanged() throws Exception {
        String allowed = IntStream.rangeClosed(0x21, 0x1FFFF)
                .filter(codePoint -> !Character.isWhitespace(codePoint) && !Character.isSpaceChar(codePoint))
                .filter(codePoint -> MinutesPdf.unsupported(Character.toString(codePoint)).isEmpty())
                .mapToObj(Character::toString)
                .collect(Collectors.joining(" "));
        assertThat(allowed).contains("₹", "é", "Ā", "ṭ", "Ж", "Ω");

        try (PDDocument document = Loader.loadPDF(MinutesPdf.render(content(allowed)))) {
            String extracted = normalise(new PDFTextStripper().getText(document))
                    .replaceAll(" ?" + FOOTER + " ?Page \\d+ of \\d+ ?", " ");
            List<String> got = List.of(normalise(extracted).split(" "));
            List<String> expected = List.of(normalise(HEADING + " " + String.join(" ", DETAILS) + " " + allowed)
                    .split(" "));
            List<String> differences = IntStream.range(0, Math.min(got.size(), expected.size()))
                    .filter(i -> !got.get(i).equals(expected.get(i)))
                    .mapToObj(i -> codePoints(expected.get(i)) + " came out as " + codePoints(got.get(i)))
                    .limit(40)
                    .toList();
            assertThat(differences).isEmpty();
            assertThat(got).hasSameSizeAs(expected);
        }
    }

    @Test
    void longTextWrapsOverPagesWithoutReplacingAnything() throws Exception {
        String paragraph = "The committee discussed the repair of the water tank and the lift. ".repeat(40);
        String body = (paragraph + "\n\n").repeat(6) + "Amount: ₹ 5,000 " + "x".repeat(300);
        try (PDDocument document = Loader.loadPDF(MinutesPdf.render(content(body)))) {
            assertThat(document.getNumberOfPages()).isGreaterThan(1);
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains("Amount: ₹ 5,000", "Page 2 of " + document.getNumberOfPages());
            assertThat(text).doesNotContain("?");
            assertThat(normalise(text).replace(" ", "")).contains("x".repeat(300));
        }
    }

    /** Text with line wrapping undone: every run of whitespace, line breaks included, as one space. */
    private static String normalise(String text) {
        return text.strip().replaceAll("\\s+", " ");
    }

    private static String codePoints(String text) {
        return text.codePoints().mapToObj(codePoint -> String.format("U+%04X", codePoint))
                .collect(Collectors.joining(" "));
    }

    private static <T> List<T> toList(Iterable<T> items) {
        List<T> list = new java.util.ArrayList<>();
        items.forEach(list::add);
        return list;
    }

    private static MinutesPdf.Content content(String body) {
        return new MinutesPdf.Content(HEADING, DETAILS, body, FOOTER, CONFIRMED_AT);
    }
}
