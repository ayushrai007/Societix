package com.societix.governance.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders a notice body's Markdown to HTML with a fixed allow-list (SOC-166): paragraphs, line breaks,
 * {@code #} to {@code ###} headings, bulleted and numbered lists, bold, italic, inline code and links
 * to {@code https:}, {@code http:} or {@code mailto:} addresses. Everything is HTML-escaped before any
 * Markdown is read, so raw HTML in a body is shown as text and never rendered.
 */
public final class NoticeMarkdown {

    private static final Pattern HEADING = Pattern.compile("^(#{1,3})\\s+(.+)$");
    private static final Pattern BULLET = Pattern.compile("^[-*]\\s+(.+)$");
    private static final Pattern NUMBERED = Pattern.compile("^\\d{1,3}[.)]\\s+(.+)$");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]\\n]{1,200})]\\(((?:https?://|mailto:)[^\\s)\"'<>]{1,500})\\)");
    private static final Pattern CODE = Pattern.compile("`([^`\\n]{1,200})`");
    private static final Pattern BOLD = Pattern.compile("\\*\\*([^*\\n]+)\\*\\*");
    private static final Pattern ITALIC = Pattern.compile("(?<![*\\w])\\*([^*\\n]+)\\*(?![*\\w])");

    private NoticeMarkdown() {}

    public static String toHtml(String markdown) {
        List<String> blocks = new ArrayList<>();
        List<String> paragraph = new ArrayList<>();
        List<String> items = new ArrayList<>();
        String listTag = null;
        for (String raw : markdown.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            String line = raw.strip();
            Matcher heading = HEADING.matcher(line);
            Matcher bullet = BULLET.matcher(line);
            Matcher numbered = NUMBERED.matcher(line);
            if (line.isEmpty()) {
                listTag = closeList(blocks, listTag, items);
                flush(blocks, paragraph);
            } else if (heading.matches()) {
                listTag = closeList(blocks, listTag, items);
                flush(blocks, paragraph);
                int level = heading.group(1).length() + 1;
                blocks.add("<h" + level + ">" + inline(heading.group(2)) + "</h" + level + ">");
            } else if (bullet.matches() || numbered.matches()) {
                flush(blocks, paragraph);
                String itemTag = bullet.matches() ? "ul" : "ol";
                if (!itemTag.equals(listTag)) {
                    closeList(blocks, listTag, items);
                    listTag = itemTag;
                }
                items.add(inline((bullet.matches() ? bullet : numbered).group(1)));
            } else {
                listTag = closeList(blocks, listTag, items);
                paragraph.add(inline(line));
            }
        }
        closeList(blocks, listTag, items);
        flush(blocks, paragraph);
        return String.join("\n", blocks);
    }

    private static String closeList(List<String> blocks, String listTag, List<String> items) {
        if (listTag != null && !items.isEmpty()) {
            blocks.add(list(listTag, items));
        }
        return null;
    }

    /** The body as plain text for channels that cannot show HTML, such as SMS and WhatsApp. */
    public static String toPlainText(String markdown) {
        String text = LINK.matcher(markdown).replaceAll("$1 ($2)");
        text = text.replaceAll("(?m)^#{1,3}\\s+", "").replace("**", "").replace("`", "");
        return text.strip();
    }

    private static void flush(List<String> blocks, List<String> paragraph) {
        if (!paragraph.isEmpty()) {
            blocks.add("<p>" + String.join("<br>", paragraph) + "</p>");
            paragraph.clear();
        }
    }

    private static String list(String tag, List<String> items) {
        StringBuilder html = new StringBuilder("<").append(tag).append('>');
        items.forEach(item -> html.append("<li>").append(item).append("</li>"));
        items.clear();
        return html.append("</").append(tag).append('>').toString();
    }

    private static String inline(String text) {
        String html = escape(text);
        List<String> kept = new ArrayList<>();
        // Code and links first, so their text is never read as emphasis.
        html = keep(CODE, html, kept, match -> "<code>" + match.group(1) + "</code>");
        html = keep(LINK, html, kept, match -> "<a href=\"" + match.group(2) + "\" rel=\"nofollow noopener noreferrer\">"
                + match.group(1) + "</a>");
        html = BOLD.matcher(html).replaceAll("<strong>$1</strong>");
        html = ITALIC.matcher(html).replaceAll("<em>$1</em>");
        for (int i = 0; i < kept.size(); i++) {
            html = html.replace("\u0000" + i + "\u0000", kept.get(i));
        }
        return html;
    }

    private static String keep(Pattern pattern, String html, List<String> kept,
            java.util.function.Function<Matcher, String> render) {
        Matcher matcher = pattern.matcher(html);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            kept.add(render.apply(matcher));
            matcher.appendReplacement(out, Matcher.quoteReplacement("\u0000" + (kept.size() - 1) + "\u0000"));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (char c : text.replace("\u0000", "").toCharArray()) {
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
