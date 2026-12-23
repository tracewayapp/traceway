package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.text.GoRegex;
import java.util.List;
import java.util.function.Predicate;

/**
 * Keeps lines by their text.
 *
 * @param operator {@code |=}, {@code !=}, {@code |~}, {@code !~}, {@code |>} or {@code !>}
 * @param values the filter and the alternatives chained to it with {@code or}
 */
record LineFilter(String operator, List<String> values, List<Predicate<String>> tests) implements Stage {
    /** What one value looks for; throws what the pattern or regular expression parser throws. */
    static Predicate<String> test(String operator, String value) {
        return switch (operator) {
            case "|~", "!~" -> GoRegex.compile(value)::find;
            case "|>", "!>" -> LinePattern.parse(value)::matches;
            default -> line -> line.contains(value);
        };
    }

    boolean isNegated() {
        return operator.charAt(0) == '!';
    }

    @Override
    public String apply(String line, long nanos, LineLabels labels) {
        for (Predicate<String> test : tests) {
            if (test.test(line)) {
                return isNegated() ? null : line;
            }
        }
        return isNegated() ? line : null;
    }
}
