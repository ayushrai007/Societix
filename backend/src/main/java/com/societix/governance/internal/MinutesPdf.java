package com.societix.governance.internal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Calendar;
import java.util.EnumSet;
import java.util.GregorianCalendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import org.apache.fontbox.ttf.CmapLookup;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

/**
 * Renders confirmed minutes as a plain A4 PDF (SOC-168), with Apache PDFBox. The text is set in Noto Sans
 * Regular (SIL Open Font License 1.1, {@code fonts/NotoSans-Regular.ttf}), embedded as a subset, so the
 * PDF shows and carries exactly the characters it was given. The output depends only on its input: the
 * font is fixed, and the creation date and document id come from the content, so the same minutes always
 * render the same bytes.
 *
 * <p>No character is ever replaced. PDFBox lays text out glyph by glyph, without the OpenType shaping
 * (reordering, conjuncts, mark positioning) that Indian scripts need, so the PDF shows only text that
 * needs none: Latin, Greek and Cyrillic letters and the common punctuation, digits and symbols that the
 * font covers, such as the rupee sign. {@link #unsupported} names anything else, and {@link #render}
 * refuses it.
 */
final class MinutesPdf {

    /** What the PDF shows: a heading, detail lines under it, the body, and a footer on every page. */
    record Content(String heading, List<String> details, String body, String footer, Instant createdAt) {}

    /**
     * Text the PDF cannot show exactly: the first place it occurs ({@code line} and {@code column} count
     * from 1, the column in characters), what it is, and up to {@value #EXAMPLES} distinct characters.
     */
    record Unsupported(String kind, int line, int column, List<Integer> characters) {

        /** For example {@code Devanagari script at line 3, column 1 (न U+0928, म U+092E)}. */
        String describe() {
            StringBuilder out = new StringBuilder(kind).append(" at line ").append(line).append(", column ")
                    .append(column).append(" (");
            for (int i = 0; i < characters.size(); i++) {
                int codePoint = characters.get(i);
                if (i > 0) {
                    out.append(", ");
                }
                if (visible(codePoint)) {
                    out.appendCodePoint(codePoint).append(' ');
                }
                out.append(String.format(Locale.ROOT, "U+%04X", codePoint));
            }
            return out.append(')').toString();
        }
    }

    private static final String FONT = "fonts/NotoSans-Regular.ttf";
    private static final int EXAMPLES = 3;
    private static final Set<Character.UnicodeScript> SCRIPTS = EnumSet.of(Character.UnicodeScript.COMMON,
            Character.UnicodeScript.LATIN, Character.UnicodeScript.GREEK, Character.UnicodeScript.CYRILLIC);
    private static final byte[] FONT_BYTES;
    private static final BitSet COVERED = new BitSet();

    static {
        try (InputStream in = MinutesPdf.class.getClassLoader().getResourceAsStream(FONT)) {
            if (in == null) {
                throw new IllegalStateException("The minutes font " + FONT + " is missing");
            }
            FONT_BYTES = in.readAllBytes();
            try (TrueTypeFont font = new TTFParser().parse(new RandomAccessReadBuffer(FONT_BYTES))) {
                CmapLookup cmap = font.getUnicodeCmapLookup();
                for (int glyph = 1; glyph < font.getNumberOfGlyphs(); glyph++) {
                    List<Integer> codes = cmap.getCharCodes(glyph);
                    if (codes != null) {
                        codes.forEach(COVERED::set);
                    }
                }
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("The minutes font could not be read", exception);
        }
    }

    private static final float MARGIN = 56;
    private static final float HEADING_SIZE = 15;
    private static final float TEXT_SIZE = 10.5f;
    private static final float FOOTER_SIZE = 7.5f;
    private static final float LEADING = 14.5f;
    private static final PDRectangle PAGE = PDRectangle.A4;
    private static final float WIDTH = PAGE.getWidth() - 2 * MARGIN;

    private MinutesPdf() {}

    private record Line(String text, float size) {}

    /**
     * What in {@code text} the PDF cannot show exactly, grouped by kind (a script such as Devanagari, a
     * combining mark, a ligature character, a control or formatting character, or a character the font
     * lacks), in the order
     * each kind first occurs. Line breaks and tabs are layout and always allowed. Empty when all of the
     * text can be rendered.
     */
    static List<Unsupported> unsupported(String text) {
        Map<String, Unsupported> found = new LinkedHashMap<>();
        int line = 1;
        int column = 0;
        int[] codePoints = text.codePoints().toArray();
        for (int i = 0; i < codePoints.length; i++) {
            int codePoint = codePoints[i];
            if (codePoint == '\n' || (codePoint == '\r' && (i + 1 == codePoints.length || codePoints[i + 1] != '\n'))) {
                line++;
                column = 0;
                continue;
            }
            if (codePoint == '\r') {
                continue;
            }
            column++;
            String kind = kind(codePoint);
            if (kind == null) {
                continue;
            }
            Unsupported first = found.get(kind);
            if (first == null) {
                found.put(kind, new Unsupported(kind, line, column, List.of(codePoint)));
            } else if (first.characters().size() < EXAMPLES && !first.characters().contains(codePoint)) {
                List<Integer> characters = new ArrayList<>(first.characters());
                characters.add(codePoint);
                found.put(kind, new Unsupported(kind, first.line(), first.column(), List.copyOf(characters)));
            }
        }
        return List.copyOf(found.values());
    }

    /** Why the PDF cannot show this character, or null when it can. */
    private static String kind(int codePoint) {
        if (codePoint == '\t') {
            return null;
        }
        int type = Character.getType(codePoint);
        if (type == Character.CONTROL) {
            return "control character";
        }
        if (type == Character.FORMAT || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
            return "invisible formatting character";
        }
        Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
        if (!SCRIPTS.contains(script) && script != Character.UnicodeScript.INHERITED
                && script != Character.UnicodeScript.UNKNOWN) {
            return title(script.name()) + " script";
        }
        if (isMark(codePoint)) {
            return "combining mark";
        }
        // Text extraction spells a ligature such as U+FB01 as its letters, so the PDF would not give it back.
        if (Character.UnicodeBlock.of(codePoint) == Character.UnicodeBlock.ALPHABETIC_PRESENTATION_FORMS) {
            return "ligature character";
        }
        if (!COVERED.get(codePoint)) {
            return "character the PDF font lacks";
        }
        return null;
    }

    /** Whether a message may show the character itself next to its code point. */
    private static boolean visible(int codePoint) {
        return switch (Character.getType(codePoint)) {
            case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                    Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED -> false;
            default -> !isMark(codePoint);
        };
    }

    private static boolean isMark(int codePoint) {
        int type = Character.getType(codePoint);
        return type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
                || type == Character.COMBINING_SPACING_MARK;
    }

    private static String title(String name) {
        StringBuilder out = new StringBuilder();
        for (String word : name.toLowerCase(Locale.ROOT).split("_")) {
            if (!out.isEmpty()) {
                out.append(' ');
            }
            out.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return out.toString();
    }

    /**
     * Renders the content. Every string must pass {@link #unsupported}; the PDF never shows a character
     * other than the one it was given.
     *
     * @throws IllegalArgumentException when some text cannot be shown exactly
     */
    static byte[] render(Content content) {
        List<String> all = new ArrayList<>(content.details());
        all.add(content.heading());
        all.add(content.body());
        all.add(content.footer());
        for (String text : all) {
            List<Unsupported> unsupported = unsupported(text);
            if (!unsupported.isEmpty()) {
                throw new IllegalArgumentException("The minutes PDF cannot show " + unsupported.get(0).describe());
            }
        }
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDType0Font font = PDType0Font.load(document, new ByteArrayInputStream(FONT_BYTES), true);
            List<Line> lines = new ArrayList<>();
            for (String part : wrap(content.heading(), font, HEADING_SIZE)) {
                lines.add(new Line(part, HEADING_SIZE));
            }
            lines.add(new Line("", TEXT_SIZE));
            for (String detail : content.details()) {
                for (String part : wrap(detail, font, TEXT_SIZE)) {
                    lines.add(new Line(part, TEXT_SIZE));
                }
            }
            lines.add(new Line("", TEXT_SIZE));
            for (String paragraph : content.body().replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
                for (String part : wrap(paragraph, font, TEXT_SIZE)) {
                    lines.add(new Line(part, TEXT_SIZE));
                }
            }
            int perPage = (int) Math.floor((PAGE.getHeight() - 2 * MARGIN - 2 * LEADING) / LEADING);
            int pages = Math.max(1, (lines.size() + perPage - 1) / perPage);

            PDDocumentInformation info = document.getDocumentInformation();
            info.setTitle(content.heading());
            info.setCreator("Societix");
            info.setProducer("Societix");
            info.setCreationDate(calendar(content.createdAt()));
            info.setModificationDate(calendar(content.createdAt()));
            for (int page = 0; page < pages; page++) {
                PDPage pdPage = new PDPage(PAGE);
                document.addPage(pdPage);
                try (PDPageContentStream stream = new PDPageContentStream(document, pdPage)) {
                    float y = PAGE.getHeight() - MARGIN;
                    for (Line line : lines.subList(page * perPage, Math.min(lines.size(), (page + 1) * perPage))) {
                        y -= LEADING;
                        if (!line.text().isEmpty()) {
                            write(stream, font, line.size(), MARGIN, y, line.text());
                        }
                    }
                    write(stream, font, FOOTER_SIZE, MARGIN, MARGIN / 2, content.footer());
                    String number = "Page " + (page + 1) + " of " + pages;
                    write(stream, font, FOOTER_SIZE,
                            PAGE.getWidth() - MARGIN - width(font, FOOTER_SIZE, number), MARGIN / 2, number);
                }
            }
            // A fixed document id; otherwise PDFBox derives one from the clock and no two renders match.
            byte[] id = Arrays.copyOf(sha256(content.toString()), 16);
            COSArray ids = new COSArray();
            ids.add(new COSString(id));
            ids.add(new COSString(id));
            document.getDocument().getTrailer().setItem(COSName.ID, ids);
            document.save(out);
            return out.toByteArray();
        } catch (IOException exception) {
            throw new UncheckedIOException("The minutes PDF could not be rendered", exception);
        }
    }

    private static void write(PDPageContentStream stream, PDFont font, float size, float x, float y, String text)
            throws IOException {
        stream.beginText();
        stream.setFont(font, size);
        stream.newLineAtOffset(x, y);
        stream.showText(text);
        stream.endText();
    }

    /**
     * Breaks a paragraph into lines that fit the text width, splitting a word only when it alone is too
     * wide. Spaces and tabs are layout: a run of them between words becomes one space or a line break.
     */
    private static List<String> wrap(String paragraph, PDFont font, float size) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : paragraph.strip().split("[ \\t]+")) {
            String candidate = line.isEmpty() ? word : line + " " + word;
            if (width(font, size, candidate) <= WIDTH) {
                line.setLength(0);
                line.append(candidate);
                continue;
            }
            if (!line.isEmpty()) {
                lines.add(line.toString());
                line.setLength(0);
            }
            String rest = word;
            while (width(font, size, rest) > WIDTH) {
                int cut = rest.offsetByCodePoints(rest.length(), -1);
                while (rest.codePointCount(0, cut) > 1 && width(font, size, rest.substring(0, cut)) > WIDTH) {
                    cut = rest.offsetByCodePoints(cut, -1);
                }
                lines.add(rest.substring(0, cut));
                rest = rest.substring(cut);
            }
            line.append(rest);
        }
        lines.add(line.toString());
        return lines;
    }

    private static float width(PDFont font, float size, String text) {
        try {
            return font.getStringWidth(text) / 1000 * size;
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static Calendar calendar(Instant instant) {
        GregorianCalendar calendar = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
        calendar.setTimeInMillis(instant.toEpochMilli());
        return calendar;
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
