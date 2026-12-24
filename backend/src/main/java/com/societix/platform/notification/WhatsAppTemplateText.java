package com.societix.platform.notification;

/**
 * Makes text safe to send as a WhatsApp Cloud API template body parameter.
 *
 * <p>Limits, as verified on 2026-12-12:
 *
 * <ul>
 *   <li>Meta documents a maximum of 1024 characters for a template's whole body component, fixed text
 *       and parameters together ("Maximum of 1024 characters",
 *       https://developers.facebook.com/documentation/business-messaging/whatsapp/templates/components).
 *       No per-parameter limit is published, so the two parameters Societix sends (title and body) are
 *       capped at {@link #TITLE_MAX_CHARS} + {@link #BODY_MAX_CHARS} = 520 characters. That leaves at
 *       least 504 characters for the approved template's own fixed text.</li>
 *   <li>Parameter values containing newlines, tabs, or long runs of spaces are rejected at send time
 *       with HTTP 400 "(#132018) Template validation error / There's an issue with the parameters in
 *       your template" (https://developers.facebook.com/docs/whatsapp/cloud-api/support/error-codes).
 *       Meta's public pages do not spell out the character rule, so every run of whitespace, including
 *       newlines, tabs and repeated spaces, is collapsed to one space.</li>
 * </ul>
 */
public final class WhatsAppTemplateText {

    public static final int TITLE_MAX_CHARS = 120;
    public static final int BODY_MAX_CHARS = 400;

    private static final String ELLIPSIS = "…";

    private WhatsAppTemplateText() {}

    public static String title(String text) {
        return parameter(text, TITLE_MAX_CHARS);
    }

    public static String body(String text) {
        return parameter(text, BODY_MAX_CHARS);
    }

    /**
     * Returns {@code text} on one line, with every whitespace run (including newlines and tabs) replaced
     * by a single space, trimmed, and cut to at most {@code maxChars} code points. A cut text ends with
     * an ellipsis, and a cut never splits a surrogate pair.
     */
    public static String parameter(String text, int maxChars) {
        if (maxChars < 2) {
            throw new IllegalArgumentException("maxChars must be at least 2");
        }
        String singleLine = text.replaceAll("[\\s\\u00A0\\u2028\\u2029]+", " ").strip();
        if (singleLine.codePointCount(0, singleLine.length()) <= maxChars) {
            return singleLine;
        }
        int end = singleLine.offsetByCodePoints(0, maxChars - 1);
        return singleLine.substring(0, end).stripTrailing() + ELLIPSIS;
    }
}
