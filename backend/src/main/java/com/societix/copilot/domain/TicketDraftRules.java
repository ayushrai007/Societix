package com.societix.copilot.domain;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Suggests a helpdesk ticket draft from the member's own question (SOC-181, AI-03), by fixed rules and
 * with no model: the title is the question's first sentence, the description the question itself, and
 * the category the first whose words appear in it, else {@code OTHER}. The member sees the suggestion
 * and confirms or changes every field before a ticket is raised; no assistant text is ever put in it.
 */
public final class TicketDraftRules {

    /** The longest suggested title; the member may write a longer one, up to the ticket's own limit. */
    public static final int MAX_TITLE_LENGTH = 120;

    static final String OTHER = "OTHER";

    /** Category name to its words, tried in this order. Every name is a helpdesk ticket category. */
    private static final Map<String, Pattern> CATEGORY_WORDS = categoryWords();

    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.?!])\\s+");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private TicketDraftRules() {}

    /** A suggested ticket: what the member will see on the draft before confirming it. */
    public record Suggestion(String title, String description, String category) {

        @Override
        public String toString() {
            // The text is the member's own words: never in a log line.
            return "Suggestion[category=" + category + "]";
        }
    }

    /**
     * The suggestion for {@code question}, with {@code categories} the helpdesk's category names: a
     * category the helpdesk does not have is never suggested.
     */
    public static Suggestion suggest(String question, List<String> categories) {
        String description = SPACES.matcher(question.strip()).replaceAll(" ");
        return new Suggestion(title(description), description, category(description, categories));
    }

    static String title(String text) {
        String first = SENTENCE_END.split(text, 2)[0].strip();
        if (first.length() <= MAX_TITLE_LENGTH) {
            return first;
        }
        int cut = first.lastIndexOf(' ', MAX_TITLE_LENGTH - 1);
        return (cut > MAX_TITLE_LENGTH / 2 ? first.substring(0, cut) : first.substring(0, MAX_TITLE_LENGTH - 1))
                .strip() + "…";
    }

    static String category(String text, List<String> categories) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, Pattern> entry : CATEGORY_WORDS.entrySet()) {
            if (categories.contains(entry.getKey()) && entry.getValue().matcher(lower).find()) {
                return entry.getKey();
            }
        }
        return categories.contains(OTHER) ? OTHER : categories.getFirst();
    }

    private static Map<String, Pattern> categoryWords() {
        Map<String, Pattern> words = new LinkedHashMap<>();
        words.put("SECURITY", words("security", "guard", "gate", "theft", "stolen", "cctv", "camera", "intruder",
                "trespass", "stranger"));
        words.put("BILLING", words("bill", "bills", "billing", "invoice", "receipt", "dues", "payment", "paid",
                "charge", "charges", "penalty", "refund", "maintenance fee", "maintenance charges"));
        words.put("MAINTENANCE", words("leak", "leaking", "leakage", "seepage", "plumbing", "plumber", "pipe", "tap",
                "drain", "water", "electric", "electrical", "electrician", "power", "light", "lights", "lift",
                "elevator", "repair", "broken", "damage", "damaged", "crack", "paint", "pest", "garbage", "cleaning"));
        words.put("AMENITIES", words("gym", "pool", "swimming", "clubhouse", "club house", "hall", "garden", "park",
                "play area", "playground", "court", "amenity", "amenities", "booking"));
        words.put("GOVERNANCE", words("meeting", "agm", "sgm", "election", "committee", "bylaw", "bye-law", "bylaws",
                "minutes", "resolution", "vote", "voting", "notice"));
        return words;
    }

    private static Pattern words(String... words) {
        StringBuilder alternatives = new StringBuilder();
        for (String word : words) {
            if (!alternatives.isEmpty()) {
                alternatives.append('|');
            }
            alternatives.append(Pattern.quote(word));
        }
        return Pattern.compile("(?<![\\p{L}\\p{N}])(?:" + alternatives + ")(?![\\p{L}\\p{N}])");
    }
}
