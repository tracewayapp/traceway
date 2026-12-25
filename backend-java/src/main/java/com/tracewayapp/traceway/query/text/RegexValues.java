package com.tracewayapp.traceway.query.text;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The strings a regular expression matches when there are only a few, as Prometheus finds them for its label matchers:
 * literals, alternatives, groups and small character classes. The expression has to be a valid one.
 */
public final class RegexValues {
    private static final int MAX_VALUES = 256;
    private static final String CLASS_END = "]";

    /** Anything else in the expression, or too many values. */
    private static final class Unbounded extends RuntimeException {
        Unbounded() {
            super(null, null, false, false);
        }
    }

    private final String source;
    private int at;

    private RegexValues(String source) {
        this.source = source;
    }

    /** Null when the expression matches more than a list of strings. */
    public static List<String> of(String source) {
        if (source.isEmpty()) {
            return null;
        }
        List<String> literals = QueryRegex.literalAlternatives(source);
        if (literals != null) {
            return literals;
        }
        boolean isAlternation = source.indexOf('|') >= 0;
        String body = source;
        if (!isAlternation && body.startsWith("^")) {
            body = body.substring(1);
        }
        if (!isAlternation && body.endsWith("$") && !body.endsWith("\\$")) {
            body = body.substring(0, body.length() - 1);
        }
        try {
            RegexValues parser = new RegexValues(body);
            List<String> values = parser.alternatives();
            // Prometheus gives up on an alternative that is empty at the start of the text.
            return parser.at < body.length() || values.contains("") ? null : values;
        } catch (Unbounded e) {
            return null;
        }
    }

    private boolean isAt(char c) {
        return at < source.length() && source.charAt(at) == c;
    }

    private List<String> alternatives() {
        Set<String> values = new LinkedHashSet<>(sequence());
        while (isAt('|')) {
            at++;
            values.addAll(sequence());
        }
        return limited(new ArrayList<>(values));
    }

    private static List<String> limited(List<String> values) {
        if (values.size() > MAX_VALUES) {
            throw new Unbounded();
        }
        return values;
    }

    private List<String> sequence() {
        List<String> values = List.of("");
        while (at < source.length() && !isAt('|') && !isAt(')')) {
            List<String> next = element();
            if (at < source.length() && "*+?{".indexOf(source.charAt(at)) >= 0) {
                throw new Unbounded();
            }
            if ((long) values.size() * next.size() > MAX_VALUES) {
                throw new Unbounded();
            }
            List<String> joined = new ArrayList<>(values.size() * next.size());
            for (String value : values) {
                for (String end : next) {
                    joined.add(value + end);
                }
            }
            values = joined;
        }
        return values;
    }

    private List<String> element() {
        char c = source.charAt(at);
        return switch (c) {
            case '(' -> group();
            case '[' -> characterClass();
            case '\\' -> List.of(escaped());
            case '.', '^', '$', '*', '+', '?', '{' -> throw new Unbounded();
            default -> List.of(literal());
        };
    }

    private String literal() {
        int c = source.codePointAt(at);
        at += Character.charCount(c);
        return Character.toString(c);
    }

    private String escaped() {
        at++;
        if (at >= source.length() || Character.isLetterOrDigit(source.charAt(at))) {
            throw new Unbounded();
        }
        return literal();
    }

    private List<String> group() {
        at++;
        if (isAt('?')) {
            int end = source.startsWith("?:", at) ? at + 1 : source.startsWith("?P<", at) || source.startsWith("?<", at)
                ? source.indexOf('>', at) : -1;
            if (end < 0) {
                throw new Unbounded();
            }
            at = end + 1;
        }
        List<String> values = alternatives();
        if (!isAt(')')) {
            throw new Unbounded();
        }
        at++;
        return values;
    }

    private List<String> characterClass() {
        at++;
        if (isAt('^')) {
            throw new Unbounded();
        }
        Set<String> values = new LinkedHashSet<>();
        do {
            int low = classCharacter();
            int high = low;
            if (isAt('-') && !source.startsWith(CLASS_END, at + 1)) {
                at++;
                high = classCharacter();
            }
            if (high - low >= MAX_VALUES) {
                throw new Unbounded();
            }
            for (int c = low; c <= high; c++) {
                values.add(Character.toString(c));
            }
        } while (!isAt(']'));
        at++;
        return limited(new ArrayList<>(values));
    }

    private int classCharacter() {
        if (at >= source.length() || source.startsWith("[:", at)) {
            throw new Unbounded();
        }
        return (isAt('\\') ? escaped() : literal()).codePointAt(0);
    }
}
