package com.societix.copilot.domain;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds numbers in model text that appear in none of the texts it was given (SOC-181). The copilot
 * shows no model text that holds such a number: figures come only from a safe query's rows, never
 * from what a model wrote.
 *
 * <p>A number is a run of digits, with thousands separators and decimals allowed. {@code 1,000.50}
 * and {@code 1000.5} are the same number; leading zeros are ignored. Two things are not counted: a
 * list marker at the start of a line ({@code 1.} or {@code 2)}) and a source marker ({@code [3]}).
 */
public final class NumberGuard {

    private static final Pattern NUMBER = Pattern.compile("\\d[\\d,]*(?:\\.\\d+)?");
    private static final Pattern LIST_MARKER = Pattern.compile("(?m)^\\s*\\d{1,2}[.)](?=\\s)");
    private static final Pattern SOURCE_MARKER = Pattern.compile("\\[\\d{1,2}]");

    private NumberGuard() {}

    /** The numbers in {@code text}, normalised, that none of {@code grounding} contains; empty when all are. */
    public static Set<String> ungrounded(String text, Collection<String> grounding) {
        Set<String> known = new LinkedHashSet<>();
        for (String source : grounding) {
            if (source != null) {
                known.addAll(numbers(source));
            }
        }
        String checked = SOURCE_MARKER.matcher(LIST_MARKER.matcher(text).replaceAll(" ")).replaceAll(" ");
        Set<String> invented = new LinkedHashSet<>();
        for (String number : numbers(checked)) {
            if (!known.contains(number)) {
                invented.add(number);
            }
        }
        return invented;
    }

    static Set<String> numbers(String text) {
        Set<String> numbers = new LinkedHashSet<>();
        Matcher matcher = NUMBER.matcher(text);
        while (matcher.find()) {
            numbers.add(normalise(matcher.group()));
        }
        return numbers;
    }

    static String normalise(String number) {
        String plain = number.replace(",", "");
        String whole = plain;
        String fraction = "";
        int dot = plain.indexOf('.');
        if (dot >= 0) {
            whole = plain.substring(0, dot);
            fraction = plain.substring(dot + 1).replaceAll("0+$", "");
        }
        whole = whole.replaceFirst("^0+(?=\\d)", "");
        return fraction.isEmpty() ? whole : whole + "." + fraction;
    }
}
