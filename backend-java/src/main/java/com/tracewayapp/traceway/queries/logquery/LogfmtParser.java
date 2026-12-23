package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code | logfmt}: the {@code key=value} pairs of the line, or the keys asked for.
 *
 * @param strict a malformed pair is an error and ends the reading; otherwise it is skipped
 * @param keepEmpty a key without a value removes the label of its name
 */
record LogfmtParser(List<Extraction> fields, boolean strict, boolean keepEmpty) implements Stage {
    private record Pair(String key, String value) {}

    @Override
    public boolean exposesLine() {
        return true;
    }

    @Override
    public String apply(String line, long nanos, LineLabels labels) {
        Reader reader = new Reader(line, strict);
        reader.read();
        if (reader.problem != null) {
            labels.fail(LineError.LOGFMT, reader.problem);
        }
        if (fields.isEmpty()) {
            for (Pair pair : reader.pairs) {
                if (keepEmpty || !pair.value.isEmpty()) {
                    labels.extract(LineLabels.escape(pair.key), pair.value);
                }
            }
        }
        for (Extraction field : fields) {
            for (Pair pair : reader.pairs) {
                if (pair.key.equals(field.expression())) {
                    labels.extract(field.name(), pair.value);
                }
            }
        }
        return line;
    }

    private static final class Reader {
        private final String line;
        private final boolean strict;
        private final List<Pair> pairs = new ArrayList<>();
        private String problem;
        private int at;

        Reader(String line, boolean strict) {
            this.line = line;
            this.strict = strict;
        }

        private boolean hasNext() {
            return at < line.length();
        }

        private void skipWord() {
            while (hasNext() && line.charAt(at) > ' ') {
                at++;
            }
        }

        void read() {
            while (problem == null) {
                while (hasNext() && line.charAt(at) <= ' ') {
                    at++;
                }
                if (!hasNext()) {
                    return;
                }
                int start = at;
                while (hasNext() && line.charAt(at) > ' ' && line.charAt(at) != '=' && line.charAt(at) != '"') {
                    at++;
                }
                String key = line.substring(start, at);
                if (key.isEmpty() || hasNext() && line.charAt(at) == '"') {
                    fail("unexpected character at position " + GoStrings.utf8Length(line.substring(0, at)));
                    skipWord();
                } else if (!hasNext() || line.charAt(at) <= ' ') {
                    pairs.add(new Pair(key, ""));
                } else {
                    at++;
                    value(key);
                }
            }
        }

        private void fail(String message) {
            if (strict) {
                problem = message;
            }
        }

        private void value(String key) {
            if (!hasNext() || line.charAt(at) != '"') {
                int start = at;
                skipWord();
                pairs.add(new Pair(key, line.substring(start, at)));
                return;
            }
            int end = at + 1;
            while (end < line.length() && line.charAt(end) != '"') {
                end += line.charAt(end) == '\\' ? 2 : 1;
            }
            if (end >= line.length()) {
                fail("unterminated quoted value for " + key);
                at = line.length();
                return;
            }
            String value = GoStrings.unquote(line.substring(at, end + 1));
            at = end + 1;
            if (value == null) {
                fail("invalid quoted value for " + key + ": invalid syntax");
            } else {
                pairs.add(new Pair(key, value));
            }
        }
    }
}
