package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promql.labels.Matcher;

/** Keeps lines by their labels. */
sealed interface LabelFilter extends Stage {
    boolean test(LineLabels labels);

    /** Whether a value that does not convert can set {@code __error__}. */
    boolean comparesNumbers();

    @Override
    default String apply(String line, long nanos, LineLabels labels) {
        return test(labels) ? line : null;
    }

    record And(LabelFilter left, LabelFilter right) implements LabelFilter {
        @Override
        public boolean test(LineLabels labels) {
            return left.test(labels) && right.test(labels);
        }

        @Override
        public boolean comparesNumbers() {
            return left.comparesNumbers() || right.comparesNumbers();
        }
    }

    record Or(LabelFilter left, LabelFilter right) implements LabelFilter {
        @Override
        public boolean test(LineLabels labels) {
            return left.test(labels) || right.test(labels);
        }

        @Override
        public boolean comparesNumbers() {
            return left.comparesNumbers() || right.comparesNumbers();
        }
    }

    record Text(Matcher matcher) implements LabelFilter {
        @Override
        public boolean test(LineLabels labels) {
            return matcher.matches(labels.get(matcher.name()));
        }

        @Override
        public boolean comparesNumbers() {
            return false;
        }
    }

    record Number(String name, String operator, Units units, double value) implements LabelFilter {
        @Override
        public boolean test(LineLabels labels) {
            // Once a line has an error, only text filters can drop it, as in Loki.
            if (labels.hasError()) {
                return true;
            }
            if (!labels.has(name)) {
                return false;
            }
            double found;
            try {
                found = units.convert(labels.get(name));
            } catch (RuntimeException e) {
                labels.fail(LineError.LABEL_FILTER, e.getMessage());
                return true;
            }
            return switch (operator) {
                case "==" -> found == value;
                case "!=" -> found != value;
                case ">" -> found > value;
                case ">=" -> found >= value;
                case "<" -> found < value;
                default -> found <= value;
            };
        }

        @Override
        public boolean comparesNumbers() {
            return true;
        }
    }
}
