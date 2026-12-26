package com.societix.copilot.domain;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Replaces personal data in a member's question with typed placeholders before the question reaches a
 * model (SOC-181, decided 2026-12-26). Deterministic, in-process and with no model of its own: what it
 * finds comes from the society's own directory (the names of its members, workers and recent visitors,
 * unit labels, vehicle numbers) and from fixed patterns for Indian identifiers.
 *
 * <p>Each value becomes {@code [KIND_n]}, numbered per kind in order of first appearance, and the same
 * value in one question gets the same placeholder ({@code "B-1204"} and {@code "B wing 1204"} are one
 * unit). The placeholder-to-value mapping stays inside the {@link Masked} result, for that one question:
 * it has no accessor and is not in its {@code toString}, so it cannot be sent, logged or stored by
 * accident. {@link Masked#restore} puts the member's own words back into the model's reply ([Decided
 * 2026-12-26]), only for placeholders this question produced.
 *
 * <p>The patterns, highest precedence first, so a longer or more specific match wins an overlap:
 * <ol>
 *   <li>{@code EMAIL}: an e-mail address;
 *   <li>{@code UPI}: a UPI ID, a handle at a provider with no dot ({@code name@okaxis}, {@code 98...@ybl});
 *   <li>{@code AADHAAR}: twelve digits, first 2 to 9, grouped 4-4-4 or not, that pass the Verhoeff check;
 *   <li>{@code PHONE}: an Indian mobile (6 to 9 then nine digits, with {@code +91}, {@code 91},
 *       {@code 0091} or {@code 0} in front and any spaces or dashes) or a landline ({@code 0} or
 *       {@code +91} with an STD code, ten digits in all);
 *   <li>{@code PAN}: five letters (the fourth a holder type), four digits, one letter;
 *   <li>{@code VEHICLE}: a registration with an Indian state or territory code ({@code MH 12 AB 1234},
 *       {@code dl3cab1234}), a Bharat series number ({@code 22 BH 1234 AA}), or one of the society's own
 *       registered vehicles however it is spaced;
 *   <li>{@code UNIT}: a flat written as {@code B-1204}, {@code B/302} or {@code B1204}, after a word such
 *       as flat, unit or house ({@code flat 302}, {@code flat no. 12}), with a wing, block or tower
 *       ({@code wing A 12}, {@code A wing 1204}, {@code tower 3 1204}), or one of the society's own
 *       unit labels with its block;
 *   <li>{@code PERSON}: a name from the directory (a member's, a worker's or a recent visitor's), whole or a single name of three letters or
 *       more that is not a common word ({@code Sharma}, {@code Sharmaji}), and any name after a title
 *       ({@code Mr}, {@code Smt}, {@code Shri}, {@code Dr}) or before or on an address form ({@code ji},
 *       {@code bhai}, {@code didi}, {@code aunty}; {@code Mehtaji}, {@code Rameshbhai});
 *   <li>{@code NUMBER}: any other run of nine or more digits, or twelve or sixteen digits in groups of
 *       four (an account number, a mistyped Aadhaar, a virtual ID).
 * </ol>
 *
 * <p>Numbers are read in any script the question can be typed in: every Unicode decimal digit
 * (Devanagari {@code ९८७६५}, Bengali, Gujarati, Gurmukhi, Odia, Tamil, Telugu, Kannada, Malayalam,
 * fullwidth and the rest of {@code \p{Nd}}) is read as its ASCII digit for matching, and one number may
 * mix scripts. The patterns run on that view of the question, with each of its characters mapped back to
 * where it came from, so the span replaced is the member's own and {@link Masked#restore} puts back the
 * digits in the script they typed. The same number in two scripts is one value with one placeholder.
 *
 * <p>What it cannot find: a name that is not in the directory and has no title or address form next to
 * it, written in Latin script; a name in Devanagari or another script unless it is in the directory in
 * that script; a flat number with no word or block next to it.
 */
public final class PersonalDataMasker {

    /** The kinds of personal data replaced, each the stem of its placeholder. */
    public enum Kind { PERSON, UNIT, PHONE, EMAIL, UPI, PAN, AADHAAR, VEHICLE, NUMBER }

    /** A placeholder this masker writes, as the model may echo it. */
    public static final Pattern PLACEHOLDER = Pattern.compile(
            "\\[(?:PERSON|UNIT|PHONE|EMAIL|UPI|PAN|AADHAAR|VEHICLE|NUMBER)_\\d{1,4}]");
    /** What a member may type that reads as one of our placeholders, its number in any script. */
    private static final Pattern TYPED_PLACEHOLDER = Pattern.compile(
            "\\[(?:PERSON|UNIT|PHONE|EMAIL|UPI|PAN|AADHAAR|VEHICLE|NUMBER)_\\p{Nd}{1,4}]");

    /** One unit of the society: its label and, where it has them, its block's name and legacy wing. */
    public record Unit(String label, String block, String wing) {}

    /**
     * What the society knows about its own people and places, read under its tenant for one question and
     * dropped with it. {@code names} holds every person's name it knows: members, workers and recent
     * visitors alike, all masked as {@code PERSON}.
     */
    public record Directory(Collection<String> names, Collection<Unit> units, Collection<String> vehicles) {
        public static final Directory EMPTY = new Directory(List.of(), List.of(), List.of());

        public Directory {
            names = List.copyOf(names);
            units = List.copyOf(units);
            vehicles = List.copyOf(vehicles);
        }
    }

    /**
     * The masked text and how many distinct values of each kind it replaced. The values themselves, as the
     * member typed them, are held only to {@link #restore} the model's reply for this one request: no
     * accessor returns them, {@link #toString} leaves them out, and nothing here writes them anywhere.
     */
    public static final class Masked {

        private final String text;
        private final Map<Kind, Integer> counts;
        /** Each placeholder written into {@link #text}, to the member's words it replaced first. */
        private final Map<String, String> typed;

        private Masked(String text, Map<Kind, Integer> counts, Map<String, String> typed) {
            this.text = text;
            this.counts = Map.copyOf(counts);
            this.typed = Map.copyOf(typed);
        }

        /** The question with every value found replaced by its placeholder: the only text a model may get. */
        public String text() {
            return text;
        }

        /** How many distinct values of each kind were replaced. */
        public Map<Kind, Integer> counts() {
            return counts;
        }

        public boolean changed() {
            return !counts.isEmpty();
        }

        /**
         * {@code reply} with each placeholder that this question produced replaced by the member's own words
         * for it (the first spelling they typed, {@code "B-1204"} for both {@code "B-1204"} and
         * {@code "B wing 1204"}). Any other bracketed text, a placeholder the model made up ({@code
         * [PERSON_7]} when the question had one person) included, is left as it is.
         */
        public String restore(String reply) {
            if (reply == null || typed.isEmpty()) {
                return reply;
            }
            return PLACEHOLDER.matcher(reply).replaceAll(found ->
                    Matcher.quoteReplacement(typed.getOrDefault(found.group(), found.group())));
        }

        /** The masked text and the counts; never the member's values. */
        @Override
        public String toString() {
            return "Masked[text=" + text + ", counts=" + counts + "]";
        }
    }

    private static final Pattern EMAIL = Pattern.compile(
            "(?i)(?<![\\w.%+-])[a-z0-9._%+-]+@[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.[a-z]{2,}\\b");
    private static final Pattern UPI = Pattern.compile("(?i)(?<![\\w.-])[a-z0-9._-]{2,256}@[a-z][a-z0-9]{1,63}\\b");
    private static final Pattern AADHAAR = Pattern.compile("(?<![\\d+])[2-9]\\d{3}[\\s-]?\\d{4}[\\s-]?\\d{4}(?![\\d])");
    private static final Pattern MOBILE = Pattern.compile(
            "(?<![\\w+])(?:\\(?(?:\\+|00)?91\\)?[\\s-]?|0)?[6-9](?:[\\s-]?\\d){9}(?!\\d)");
    private static final Pattern LANDLINE = Pattern.compile(
            "(?<![\\w+])(?:\\+91[\\s-]?|0)\\d{2,4}[\\s-]?\\d{3,4}[\\s-]?\\d{3,4}(?!\\d)");
    private static final Pattern PAN = Pattern.compile("(?i)\\b[a-z]{3}[pchfatbljg][a-z]\\d{4}[a-z]\\b");
    private static final String STATES = "AN|AP|AR|AS|BR|CG|CH|DD|DL|DN|GA|GJ|HP|HR|JH|JK|KA|KL|LA|LD|MH|ML|MN|MP"
            + "|MZ|NL|OD|OR|PB|PY|RJ|SK|TN|TR|TS|UA|UK|UP|WB";
    /** A plate with a series: the letters make it unambiguous, so any case is read. */
    private static final Pattern PLATE_WITH_SERIES = Pattern.compile(
            "(?i)\\b(?:" + STATES + ")[\\s-]?\\d{1,2}[\\s-]?[a-z]{1,3}[\\s-]?\\d{4}\\b");
    /** An old plate with no series ({@code MH 12 1234}): upper case only, as "up 12 2026" is English. */
    private static final Pattern PLATE_WITHOUT_SERIES = Pattern.compile(
            "\\b(?:" + STATES + ")[\\s-]?\\d{1,2}[\\s-]?\\d{4}\\b");
    private static final Pattern BHARAT_PLATE = Pattern.compile("(?i)\\b\\d{2}[\\s-]?bh[\\s-]?\\d{4}[\\s-]?[a-z]{1,2}\\b");
    private static final Pattern UNIT_AFTER_WORD = Pattern.compile(
            "(?i)\\b(?:flats?|units?|apartments?|apt|house|villa|bungalow|row\\s?house|shop|office|plot|room)\\.?"
                    + "\\s*(?:no\\.?|number|num|#)?\\s*[:.]?\\s*"
                    + "(?<id>(?:[a-z]{1,2}\\d?\\s?[-/]?\\s?)?\\d{1,4}[a-z]?)\\b(?![-/]\\d)");
    private static final Pattern UNIT_CODE = Pattern.compile(
            "(?<![\\w-])(?<id>[A-Za-z]\\d?\\s?[-/]\\s?\\d{2,4}[A-Za-z]?|[A-Z]\\d{3,4})\\b(?![-/]\\d)");
    private static final Pattern UNIT_AFTER_BLOCK = Pattern.compile(
            "(?i)\\b(?:wing|block|tower|bldg|building)\\s*[-:]?\\s*"
                    + "(?<id>(?<block>[a-z]{1,2}\\d?|\\d{1,2})\\s*[-,/]?\\s*(?:(?:flat|unit)\\s*(?:no\\.?)?\\s*)?"
                    + "(?<number>\\d{1,4}[a-z]?))\\b(?![-/]\\d)");
    private static final Pattern UNIT_BEFORE_BLOCK = Pattern.compile(
            "(?i)\\b(?<id>(?<block>[a-z]{1,2}|\\d{1,2})\\s*-?\\s*(?:wing|block|tower)\\s*[-,]?\\s*"
                    + "(?:(?:flat|unit)\\s*(?:no\\.?)?\\s*)?(?<number>\\d{1,4}[a-z]?))\\b(?![-/]\\d)");
    private static final Pattern LONG_NUMBER = Pattern.compile(
            "(?<![\\d])(?:\\d{9,}|\\d{4}[\\s-]\\d{4}[\\s-]\\d{4}(?:[\\s-]\\d{4})?)(?![\\d])");
    private static final Pattern TITLED_NAME = Pattern.compile(
            "\\b(?:[Mm]r|[Mm]rs|MR|MRS|Ms|MS|Miss|[Dd]r|DR|[Ss]hri|SHRI|Shree|[Ss]ri|[Ss]mt|SMT|Kumari|Prof)\\.?\\s+"
                    + "(?<name>\\p{L}{2,}(?:\\s+\\p{Lu}\\p{Ll}+){0,2})");
    private static final Pattern ADDRESSED_NAME = Pattern.compile(
            "\\b(?<name>\\p{Lu}\\p{Ll}{2,}(?:\\s+\\p{Lu}\\p{Ll}+)?)(?:\\s*-\\s*|\\s+)"
                    + "(?:ji|Ji|JI|bhai|bhaiya|didi|aunty|auntie|uncle|saab|sahab)\\b"
                    + "|\\b(?<lower>\\p{Ll}{3,})(?:\\s*-\\s*|\\s+)ji\\b"
                    + "|\\b(?<glued>\\p{Lu}\\p{Ll}{2,}(?:ji|bhai|ben))\\b");
    /** An address form written onto a name: "Sharmaji", "Rameshbhai", "Hetalben". */
    private static final Pattern GLUED_FORM = Pattern.compile("(?:ji|bhai|ben)$");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern LETTERS = Pattern.compile("[\\p{L}\\p{M}]+");
    private static final Pattern JOINER = Pattern.compile("[\\s\\-/.]{1,3}");
    private static final int MAX_WINDOW = 5;

    /**
     * Words that are never masked as a single name even when a member has one as a name: they are the
     * words members ask with. A whole name ("Bill Gates") is still masked.
     */
    private static final Set<String> COMMON_WORDS = Set.of(("a an and are as at be been but by can could did do"
            + " does for from had has have he her his how i if in into is it its me my no not of on or our out"
            + " she so than that the their them then there these they this those to up us was we were what when"
            + " where which who whom why will with would you your yes ok okay please thank thanks haan han accha"
            + " also all any about after again before between both each few more most other same some such only"
            + " own very just now new old last next first late early today tomorrow yesterday month year week day"
            + " january february march april may june july august september october november december"
            + " monday tuesday wednesday thursday friday saturday sunday"
            + " society member members owner owners tenant tenants resident residents secretary treasurer chairman"
            + " chairperson president committee guard guards watchman security manager accountant auditor staff"
            + " maid driver cook vendor visitor visitors neighbour neighbor family wife husband son daughter"
            + " mother father brother sister friend sir madam bhai didi uncle aunty"
            + " flat flats unit units wing block tower building house villa shop office floor lift parking gate"
            + " bill bills paid pay payment payments due dues fee fees fine fund funds amount balance account"
            + " accounts ledger receipt invoice maintenance water electricity charges charge total totals income"
            + " expense expenses deposit refund rent sinking repair repairs notice meeting poll vote approve"
            + " request requests rule rules bylaw bylaws help name number phone mobile email car bike vehicle"
            + " rose joy hope faith grace sunny summer winter king prince lucky golden silver"
            // What guards type as a visitor's name when it is not a person's (SOC-181: recent visitors'
            // names are in the directory): services, trades and the delivery and cab brands.
            + " delivery courier parcel package food order cab taxi auto guest guests plumber electrician"
            + " carpenter painter gardener cleaner helper technician mechanic boy man lady unknown"
            + " amazon flipkart swiggy zomato blinkit zepto dunzo bigbasket uber ola rapido").split(" "));

    private record Span(int start, int end, Kind kind, String key) {
        int length() {
            return end - start;
        }

        boolean overlaps(Span other) {
            return start < other.end && other.start < end;
        }
    }

    private record Token(int start, int end, String text) {}

    /**
     * The question with every decimal digit, in any script, read as its ASCII digit, and for each of its
     * characters the index in the question it came from ({@code origin[text.length()]} is the question's
     * length). A digit outside the Basic Multilingual Plane is two characters in the question and one here,
     * so a span here maps back to {@code [origin[start], origin[end])} in the question.
     */
    private record DigitView(String text, int[] origin) {

        static DigitView of(String question) {
            StringBuilder ascii = new StringBuilder(question.length());
            int[] origin = new int[question.length() + 1];
            int at = 0;
            while (at < question.length()) {
                int codePoint = question.codePointAt(at);
                origin[ascii.length()] = at;
                if (Character.isDigit(codePoint)) {
                    ascii.append((char) ('0' + Character.digit(codePoint, 10)));
                } else {
                    ascii.appendCodePoint(codePoint);
                    if (Character.charCount(codePoint) == 2) {
                        origin[ascii.length() - 1] = at + 1;
                    }
                }
                at += Character.charCount(codePoint);
            }
            origin[ascii.length()] = question.length();
            return new DigitView(ascii.toString(), Arrays.copyOf(origin, ascii.length() + 1));
        }

        Span inQuestion(Span span) {
            return new Span(origin[span.start()], origin[span.end()], span.kind(), span.key());
        }
    }

    private PersonalDataMasker() {}

    /** {@code text} with every value this masker finds replaced by its placeholder. */
    public static Masked mask(String text, Directory directory) {
        // A placeholder the member typed is not one of ours: its brackets are taken away so the model's
        // placeholders are all written here.
        String input = TYPED_PLACEHOLDER.matcher(text).replaceAll(found -> Matcher.quoteReplacement(
                "(" + found.group().substring(1, found.group().length() - 1) + ")"));
        // Every pattern reads the digits as ASCII, whatever script the member typed them in; the spans
        // found are mapped back, so the question's own characters are what is replaced and restored.
        DigitView view = DigitView.of(input);
        List<Span> candidates = new ArrayList<>();
        addPatterns(view.text(), candidates);
        addDirectory(view.text(), directory, candidates);
        candidates.sort(Comparator.comparingInt((Span span) -> precedence(span.kind()))
                .thenComparing(Comparator.comparingInt(Span::length).reversed())
                .thenComparingInt(Span::start));
        List<Span> chosen = new ArrayList<>();
        for (Span candidate : candidates) {
            if (chosen.stream().noneMatch(candidate::overlaps)) {
                chosen.add(candidate);
            }
        }
        chosen.sort(Comparator.comparingInt(Span::start));
        return render(input, chosen.stream().map(view::inQuestion).toList());
    }

    /** {@code text} with every placeholder this masker writes taken out, for checks that read numbers. */
    public static String withoutPlaceholders(String text) {
        return PLACEHOLDER.matcher(text).replaceAll(" ");
    }

    /** Whether {@code digits} (digits only) passes the Verhoeff check that Aadhaar numbers carry. */
    public static boolean verhoeffValid(String digits) {
        int check = 0;
        int position = 0;
        for (int i = digits.length() - 1; i >= 0; i--, position++) {
            char digit = digits.charAt(i);
            if (digit < '0' || digit > '9') {
                return false;
            }
            check = VERHOEFF_D[check][VERHOEFF_P[position % 8][digit - '0']];
        }
        return !digits.isEmpty() && check == 0;
    }

    private static int precedence(Kind kind) {
        return switch (kind) {
            case EMAIL -> 0;
            case UPI -> 1;
            case AADHAAR -> 2;
            case PHONE -> 3;
            case PAN -> 4;
            case VEHICLE -> 5;
            case UNIT -> 6;
            case PERSON -> 7;
            case NUMBER -> 8;
        };
    }

    private static void addPatterns(String text, List<Span> spans) {
        find(text, EMAIL, Kind.EMAIL, spans);
        find(text, UPI, Kind.UPI, spans);
        Matcher aadhaar = AADHAAR.matcher(text);
        while (aadhaar.find()) {
            String digits = digits(aadhaar.group());
            if (verhoeffValid(digits)) {
                spans.add(new Span(aadhaar.start(), aadhaar.end(), Kind.AADHAAR, digits));
            }
        }
        Matcher mobile = MOBILE.matcher(text);
        while (mobile.find()) {
            String digits = digits(mobile.group());
            spans.add(new Span(mobile.start(), mobile.end(), Kind.PHONE, digits.substring(digits.length() - 10)));
        }
        Matcher landline = LANDLINE.matcher(text);
        while (landline.find()) {
            String digits = digits(landline.group());
            String national = digits.startsWith("91") && landline.group().startsWith("+") ? digits.substring(2)
                    : digits.substring(1);
            if (national.length() == 10) {
                spans.add(new Span(landline.start(), landline.end(), Kind.PHONE, national));
            }
        }
        find(text, PAN, Kind.PAN, spans);
        find(text, PLATE_WITH_SERIES, Kind.VEHICLE, spans);
        find(text, PLATE_WITHOUT_SERIES, Kind.VEHICLE, spans);
        find(text, BHARAT_PLATE, Kind.VEHICLE, spans);
        findUnit(text, UNIT_AFTER_WORD, false, spans);
        findUnit(text, UNIT_CODE, false, spans);
        findUnit(text, UNIT_AFTER_BLOCK, true, spans);
        findUnit(text, UNIT_BEFORE_BLOCK, true, spans);
        find(text, LONG_NUMBER, Kind.NUMBER, spans);
        Matcher titled = TITLED_NAME.matcher(text);
        while (titled.find()) {
            int start = titled.start("name");
            String name = titled.group("name");
            String first = name.split("\\s+")[0];
            if (!COMMON_WORDS.contains(first.toLowerCase(Locale.ROOT))) {
                spans.add(new Span(start, titled.end("name"), Kind.PERSON, phrase(name)));
            }
        }
        Matcher addressed = ADDRESSED_NAME.matcher(text);
        while (addressed.find()) {
            String group = addressed.group("name") != null ? "name" : addressed.group("lower") != null ? "lower" : "glued";
            String name = addressed.group(group);
            String bare = "glued".equals(group) ? GLUED_FORM.matcher(name).replaceFirst("") : name;
            if (!COMMON_WORDS.contains(bare.split("\\s+")[0].toLowerCase(Locale.ROOT))) {
                spans.add(new Span(addressed.start(group), addressed.end(group), Kind.PERSON, phrase(bare)));
            }
        }
    }

    private static void find(String text, Pattern pattern, Kind kind, List<Span> spans) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            spans.add(new Span(matcher.start(), matcher.end(), kind, normalised(matcher.group())));
        }
    }

    /** A unit pattern: only its {@code id} group is replaced, so "flat 302" reads "flat [UNIT_1]". */
    private static void findUnit(String text, Pattern pattern, boolean withBlock, List<Span> spans) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            // "B-1204", "wing B 1204" and "B wing 1204" are one unit: the key is the block and the number.
            String key = withBlock ? normalised(matcher.group("block")) + normalised(matcher.group("number"))
                    : normalised(matcher.group("id"));
            spans.add(new Span(matcher.start("id"), matcher.end("id"), Kind.UNIT, key));
        }
    }

    private static void addDirectory(String text, Directory directory, List<Span> spans) {
        Set<String> names = new HashSet<>();
        for (String name : directory.names()) {
            if (name == null) {
                continue;
            }
            List<String> words = new ArrayList<>();
            Matcher letters = LETTERS.matcher(name.toLowerCase(Locale.ROOT));
            while (letters.find()) {
                words.add(letters.group());
            }
            String whole = String.join(" ", words);
            if (words.isEmpty() || "name not given".equals(whole)) {
                continue;
            }
            if (words.size() > 1 || maskable(words.get(0))) {
                names.add(whole);
            }
            for (String word : words) {
                if (maskable(word)) {
                    names.add(word);
                }
            }
        }
        // Each way of writing a unit, to one key: its block's short code and its label, as the unit
        // patterns key "B-1204" and "B wing 1204", so "Tower B 1204" and "B-1204" are one unit too.
        Map<String, String> units = new HashMap<>();
        for (Unit unit : directory.units()) {
            String label = normalised(unit.label());
            if (label.isEmpty()) {
                continue;
            }
            if (hasLetter(label) && hasDigit(label)) {
                units.putIfAbsent(label, label);
            }
            for (String block : new String[] {unit.block(), unit.wing()}) {
                if (block == null || normalised(block).isEmpty()) {
                    continue;
                }
                String[] parts = block.strip().split("\\s+");
                String code = normalised(parts[parts.length - 1]);
                String key = (code.isEmpty() ? normalised(block) : code) + label;
                units.putIfAbsent(normalised(block) + label, key);
                if (parts.length > 1 && !code.isEmpty() && code.length() <= 3) {
                    units.putIfAbsent(code + label, key);
                }
            }
        }
        Set<String> vehicles = new HashSet<>();
        for (String vehicle : directory.vehicles()) {
            String plate = normalised(vehicle);
            if (plate.length() >= 4 && hasDigit(plate)) {
                vehicles.add(plate);
            }
        }

        List<Token> tokens = new ArrayList<>();
        Matcher word = WORD.matcher(text);
        while (word.find()) {
            tokens.add(new Token(word.start(), word.end(), word.group()));
        }
        for (int i = 0; i < tokens.size(); i++) {
            int last = i;
            for (int j = i + 1; j < tokens.size() && j < i + MAX_WINDOW; j++) {
                if (!JOINER.matcher(text.substring(tokens.get(j - 1).end(), tokens.get(j).start())).matches()) {
                    break;
                }
                last = j;
            }
            for (int j = last; j >= i; j--) {
                Token first = tokens.get(i);
                Token end = tokens.get(j);
                StringBuilder joined = new StringBuilder();
                StringBuilder spoken = new StringBuilder();
                boolean lettersOnly = true;
                for (int k = i; k <= j; k++) {
                    String part = tokens.get(k).text();
                    joined.append(part.toUpperCase(Locale.ROOT));
                    spoken.append(k > i ? " " : "").append(part.toLowerCase(Locale.ROOT));
                    lettersOnly &= LETTERS.matcher(part).matches();
                }
                String key = joined.toString();
                if (hasDigit(key) && (j > i || hasLetter(key))) {
                    if (vehicles.contains(key)) {
                        spans.add(new Span(first.start(), end.end(), Kind.VEHICLE, key));
                    } else if (units.containsKey(key)) {
                        spans.add(new Span(first.start(), end.end(), Kind.UNIT, units.get(key)));
                    }
                }
                if (lettersOnly) {
                    String said = spoken.toString();
                    boolean known = names.contains(said);
                    if (!known && i == j && GLUED_FORM.matcher(said).find()) {
                        // "Sharmaji": the name with the address form written on.
                        said = GLUED_FORM.matcher(said).replaceFirst("");
                        known = said.length() >= 3 && names.contains(said);
                    }
                    if (known) {
                        spans.add(new Span(first.start(), end.end(), Kind.PERSON, said));
                    }
                }
            }
        }
    }

    private static Masked render(String text, List<Span> chosen) {
        Map<Kind, Map<String, Integer>> numbers = new EnumMap<>(Kind.class);
        Map<String, String> typed = new HashMap<>();
        StringBuilder out = new StringBuilder(text.length() + 16 * chosen.size());
        int at = 0;
        for (Span span : chosen) {
            Map<String, Integer> seen = numbers.computeIfAbsent(span.kind(), kind -> new LinkedHashMap<>());
            Integer number = seen.get(span.key());
            if (number == null && span.kind() == Kind.PERSON && !span.key().contains(" ")) {
                // "Sharma" after "Rohit Sharma" is the same person, when only one name said so far has it.
                Set<Integer> holders = new HashSet<>();
                for (Map.Entry<String, Integer> earlier : seen.entrySet()) {
                    if ((" " + earlier.getKey() + " ").contains(" " + span.key() + " ")) {
                        holders.add(earlier.getValue());
                    }
                }
                if (holders.size() == 1) {
                    number = holders.iterator().next();
                    seen.put(span.key(), number);
                }
            }
            if (number == null) {
                number = (int) seen.values().stream().distinct().count() + 1;
                seen.put(span.key(), number);
            }
            String placeholder = "[" + span.kind().name() + "_" + number + "]";
            typed.putIfAbsent(placeholder, text.substring(span.start(), span.end()));
            out.append(text, at, span.start()).append(placeholder);
            at = span.end();
        }
        out.append(text, at, text.length());
        Map<Kind, Integer> counts = new EnumMap<>(Kind.class);
        numbers.forEach((kind, seen) -> counts.put(kind, (int) seen.values().stream().distinct().count()));
        return new Masked(out.toString(), counts, typed);
    }

    private static boolean maskable(String word) {
        return word.length() >= 3 && !COMMON_WORDS.contains(word);
    }

    private static String phrase(String name) {
        return String.join(" ", name.toLowerCase(Locale.ROOT).strip().split("\\s+"));
    }

    /** Letters and digits only, upper case, with every decimal digit as its ASCII digit. */
    private static String normalised(String value) {
        return value == null ? "" : DigitView.of(value.replaceAll("[^\\p{L}\\p{N}]", ""))
                .text().toUpperCase(Locale.ROOT);
    }

    private static String digits(String value) {
        return value.replaceAll("\\D", "");
    }

    private static boolean hasDigit(String value) {
        return value.chars().anyMatch(Character::isDigit);
    }

    private static boolean hasLetter(String value) {
        return value.chars().anyMatch(Character::isLetter);
    }

    private static final int[][] VERHOEFF_D = {
            {0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, {1, 2, 3, 4, 0, 6, 7, 8, 9, 5}, {2, 3, 4, 0, 1, 7, 8, 9, 5, 6},
            {3, 4, 0, 1, 2, 8, 9, 5, 6, 7}, {4, 0, 1, 2, 3, 9, 5, 6, 7, 8}, {5, 9, 8, 7, 6, 0, 4, 3, 2, 1},
            {6, 5, 9, 8, 7, 1, 0, 4, 3, 2}, {7, 6, 5, 9, 8, 2, 1, 0, 4, 3}, {8, 7, 6, 5, 9, 3, 2, 1, 0, 4},
            {9, 8, 7, 6, 5, 4, 3, 2, 1, 0}};
    private static final int[][] VERHOEFF_P = {
            {0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, {1, 5, 7, 6, 2, 8, 3, 0, 9, 4}, {5, 8, 0, 3, 7, 9, 6, 1, 4, 2},
            {8, 9, 1, 6, 0, 4, 3, 5, 2, 7}, {9, 4, 5, 3, 1, 2, 7, 6, 8, 0}, {4, 2, 8, 6, 5, 7, 3, 9, 0, 1},
            {2, 7, 9, 3, 8, 0, 6, 4, 1, 5}, {7, 0, 4, 6, 9, 1, 3, 2, 5, 8}};
}
