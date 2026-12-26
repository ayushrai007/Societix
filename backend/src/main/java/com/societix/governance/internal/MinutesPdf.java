package com.societix.governance.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

/**
 * Renders confirmed minutes as a plain A4 PDF (SOC-168), with Apache PDFBox. The output depends only on
 * its input: the fonts are the standard Helvetica pair, which is never embedded, and the creation date
 * and document id come from the content, so the same minutes always render the same bytes.
 *
 * <p>Helvetica covers the Windows-1252 characters only. Anything else, such as Devanagari or the rupee
 * sign, prints as {@code ?}; the stored revision keeps the exact text and its SHA-256 is printed on
 * every page.
 */
final class MinutesPdf {

    /** What the PDF shows: a heading, detail lines under it, the body, and a footer on every page. */
    record Content(String heading, List<String> details, String body, String footer, Instant createdAt) {}

    private static final float MARGIN = 56;
    private static final float HEADING_SIZE = 15;
    private static final float TEXT_SIZE = 10.5f;
    private static final float FOOTER_SIZE = 7.5f;
    private static final float LEADING = 14.5f;
    private static final PDRectangle PAGE = PDRectangle.A4;
    private static final float WIDTH = PAGE.getWidth() - 2 * MARGIN;

    private MinutesPdf() {}

    private record Line(String text, boolean bold, float size) {}

    static byte[] render(Content content) {
        PDType1Font regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
        PDType1Font bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
        Map<Integer, Boolean> encodable = new HashMap<>();
        List<Line> lines = new ArrayList<>();
        for (String part : wrap(printable(content.heading(), bold, encodable), bold, HEADING_SIZE)) {
            lines.add(new Line(part, true, HEADING_SIZE));
        }
        lines.add(new Line("", false, TEXT_SIZE));
        for (String detail : content.details()) {
            for (String part : wrap(printable(detail, regular, encodable), regular, TEXT_SIZE)) {
                lines.add(new Line(part, false, TEXT_SIZE));
            }
        }
        lines.add(new Line("", false, TEXT_SIZE));
        for (String paragraph : content.body().replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            for (String part : wrap(printable(paragraph, regular, encodable), regular, TEXT_SIZE)) {
                lines.add(new Line(part, false, TEXT_SIZE));
            }
        }
        int perPage = (int) Math.floor((PAGE.getHeight() - 2 * MARGIN - 2 * LEADING) / LEADING);
        int pages = Math.max(1, (lines.size() + perPage - 1) / perPage);
        String footer = printable(content.footer(), regular, encodable);

        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDDocumentInformation info = document.getDocumentInformation();
            info.setTitle(printable(content.heading(), regular, encodable));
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
                            write(stream, line.bold() ? bold : regular, line.size(), MARGIN, y, line.text());
                        }
                    }
                    write(stream, regular, FOOTER_SIZE, MARGIN, MARGIN / 2, footer);
                    String number = "Page " + (page + 1) + " of " + pages;
                    write(stream, regular, FOOTER_SIZE,
                            PAGE.getWidth() - MARGIN - width(regular, FOOTER_SIZE, number), MARGIN / 2, number);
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

    private static void write(PDPageContentStream stream, PDType1Font font, float size, float x, float y, String text)
            throws IOException {
        stream.beginText();
        stream.setFont(font, size);
        stream.newLineAtOffset(x, y);
        stream.showText(text);
        stream.endText();
    }

    /** The text with tabs as spaces and every character the font cannot draw as {@code ?}. */
    private static String printable(String text, PDType1Font font, Map<Integer, Boolean> encodable) {
        StringBuilder out = new StringBuilder(text.length());
        text.replace('\t', ' ').codePoints().forEach(codePoint -> {
            boolean ok = !Character.isISOControl(codePoint) && encodable.computeIfAbsent(codePoint, c -> {
                try {
                    font.encode(Character.toString(c));
                    return true;
                } catch (IOException | IllegalArgumentException exception) {
                    return false;
                }
            });
            out.append(ok ? Character.toString(codePoint) : "?");
        });
        return out.toString();
    }

    /** Breaks a paragraph into lines that fit the text width, splitting a word only when it alone is too wide. */
    private static List<String> wrap(String paragraph, PDType1Font font, float size) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : paragraph.strip().split(" +")) {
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
                int cut = rest.length() - 1;
                while (cut > 1 && width(font, size, rest.substring(0, cut)) > WIDTH) {
                    cut--;
                }
                lines.add(rest.substring(0, cut));
                rest = rest.substring(cut);
            }
            line.append(rest);
        }
        lines.add(line.toString());
        return lines;
    }

    private static float width(PDType1Font font, float size, String text) {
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
