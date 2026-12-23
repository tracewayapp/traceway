package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.parser.ParserOptions;
import com.tracewayapp.traceway.queries.promql.parser.PromqlParser;
import com.tracewayapp.traceway.queries.promql.parser.SequenceValue;
import com.tracewayapp.traceway.queries.text.GoDuration;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A parsed test script of Prometheus: what to load, what to evaluate and what to expect. */
final class Script {
    static final ParserOptions PARSER = new ParserOptions(true, true, true);

    private static final Pattern LOAD = Pattern.compile("^load(?:_(with_nhcb))?\\s+(.+?)$");
    private static final Pattern INSTANT =
        Pattern.compile("^eval(?:_(fail|warn|ordered|info))?\\s+instant\\s+(?:at\\s+(.+?))?\\s+(.+)$");
    private static final Pattern RANGE =
        Pattern.compile("^eval(?:_(fail|warn|info))?\\s+range\\s+from\\s+(.+)\\s+to\\s+(.+)\\s+step\\s+(.+?)\\s+(.+)$");
    private static final Pattern EXPECT =
        Pattern.compile("^expect\\s+(ordered|fail|warn|no_warn|info|no_info)(?:\\s+(regex|msg):(.+))?$");
    private static final Pattern EXPECT_RANGE =
        Pattern.compile("^expect range vector\\s+from\\s+(.+)\\s+to\\s+(.+)\\s+step\\s+(.+)$");
    private static final Pattern START_ITEM =
        Pattern.compile("([+-]?\\d+[a-wyzA-Z]*(?:\\d+[a-wyzA-Z]+)*)(?:([+-])(\\d+[a-wyzA-Z]*))?(?:x(\\d+))?");

    sealed interface Command {}

    record Clear() implements Command {}

    record Load(long gap, boolean withNative, Map<Labels, Loaded> series) implements Command {}

    record Loaded(List<SequenceValue> values, List<Long> starts) {}

    enum Expectation { ORDERED, FAIL, WARN, NO_WARN, INFO, NO_INFO }

    /** A remark or error that has to appear. */
    record Expected(String text, Predicate<String> matches) {}

    record Entry(int position, List<SequenceValue> values) {}

    /** Milliseconds throughout. */
    static final class Eval implements Command {
        int line;
        String query;
        boolean range;
        long at;
        long start;
        long end;
        long step;
        boolean instantOnly;
        Double scalar;
        String string = "";
        final Map<Labels, Entry> series = new LinkedHashMap<>();
        final Map<Expectation, List<Expected>> expectations = new EnumMap<>(Expectation.class);

        boolean expects(Expectation e) {
            return expectations.containsKey(e);
        }

        void expect(Expectation e, Expected expected) {
            expectations.computeIfAbsent(e, k -> new ArrayList<>()).add(expected);
        }
    }

    final List<Command> commands = new ArrayList<>();
    private final List<String> lines;
    private int next;

    Script(String text) {
        lines = text.lines().map(String::strip).map(l -> l.startsWith("#") ? "" : l).toList();
        while (next < lines.size()) {
            String line = lines.get(next++);
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("clear")) {
                commands.add(new Clear());
            } else if (line.startsWith("load")) {
                commands.add(load(line));
            } else {
                commands.add(eval(line));
            }
        }
    }

    private Load load(String line) {
        Matcher m = match(LOAD, line);
        Map<Labels, Loaded> series = new LinkedHashMap<>();
        List<Long> starts = null;
        for (String definition = block(); definition != null; definition = block()) {
            String[] parts = definition.split("\\s+", 2);
            if (parts[0].endsWith("@st")) {
                starts = starts(parts[1]);
                continue;
            }
            PromqlParser.SeriesDescription description = PromqlParser.parseSeries(definition, PARSER);
            series.put(description.labels(), new Loaded(description.values(), starts));
            starts = null;
        }
        return new Load(millis(m.group(2)), m.group(1) != null, series);
    }

    /** The next line of the current block, or null at its end. */
    private String block() {
        return next < lines.size() && !lines.get(next).isEmpty() ? lines.get(next++) : null;
    }

    /** Offsets of the start times from the sample times, null where there is none. */
    private static List<Long> starts(String sequence) {
        List<Long> starts = new ArrayList<>();
        for (String item : sequence.split("\\s+")) {
            if (item.startsWith("_")) {
                int count = item.length() > 1 ? Integer.parseInt(item.substring(2)) : 1;
                for (int i = 0; i < count; i++) {
                    starts.add(null);
                }
                continue;
            }
            Matcher m = match(START_ITEM, item);
            long value = signedMillis(m.group(1));
            long delta = m.group(3) == null ? 0 : signedMillis(m.group(2) + m.group(3));
            int count = m.group(4) == null ? 0 : Integer.parseInt(m.group(4));
            for (int i = 0; i <= count; i++) {
                starts.add(value + i * delta);
            }
        }
        return starts;
    }

    private static long signedMillis(String duration) {
        boolean negative = duration.startsWith("-");
        long millis = millis(negative || duration.startsWith("+") ? duration.substring(1) : duration);
        return negative ? -millis : millis;
    }

    private Eval eval(String line) {
        Eval eval = new Eval();
        eval.line = next;
        String kind;
        Matcher m = INSTANT.matcher(line);
        if (m.matches()) {
            kind = m.group(1);
            eval.at = millis(m.group(2));
            eval.start = eval.at;
            eval.query = m.group(3);
        } else {
            m = match(RANGE, line);
            kind = m.group(1);
            eval.range = true;
            eval.start = millis(m.group(2));
            eval.end = millis(m.group(3));
            eval.step = millis(m.group(4));
            eval.query = m.group(5);
        }
        PromqlParser.parse(eval.query, PARSER);
        if (kind != null) {
            eval.expect(Expectation.valueOf(kind.toUpperCase()), new Expected("anything", s -> true));
        }
        int position = 1;
        for (String expected = block(); expected != null; expected = block()) {
            if (expected.startsWith("expected_fail_message")) {
                String message = expected.substring("expected_fail_message".length()).strip();
                eval.expect(Expectation.FAIL, new Expected(message, message::equals));
            } else if (expected.startsWith("expected_fail_regexp")) {
                eval.expect(Expectation.FAIL, regex(expected.substring("expected_fail_regexp".length()).strip()));
            } else if (expected.startsWith("expect range vector")) {
                Matcher r = match(EXPECT_RANGE, expected);
                eval.start = millis(r.group(1));
                eval.end = millis(r.group(2));
                eval.step = millis(r.group(3));
                eval.at = eval.end;
                eval.instantOnly = true;
            } else if (expected.startsWith("expect string ")) {
                eval.string = GoStrings.unquote(expected.substring("expect string ".length()));
                eval.instantOnly = true;
            } else if (expected.startsWith("expect ")) {
                Matcher e = match(EXPECT, expected);
                String text = e.group(3) == null ? "" : e.group(3).strip();
                eval.expect(Expectation.valueOf(e.group(1).toUpperCase()),
                    e.group(2) == null ? new Expected("anything", s -> true)
                        : e.group(2).equals("msg") ? new Expected(text, text::equals) : regex(text));
            } else {
                Double number = number(expected);
                if (number != null) {
                    eval.scalar = number;
                } else {
                    PromqlParser.SeriesDescription d = PromqlParser.parseSeries(expected, PARSER);
                    eval.series.put(d.labels(), new Entry(position++, d.values()));
                }
            }
        }
        return eval;
    }

    private static Expected regex(String pattern) {
        Pattern compiled = Pattern.compile(pattern);
        return new Expected("/" + pattern + "/", s -> compiled.matcher(s).find());
    }

    private static Double number(String s) {
        if (s.matches("[+-]?0[xX][0-9a-fA-F]+")) {
            return (double) Long.decode(s);
        }
        try {
            return GoFloat.parse(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long millis(String duration) {
        return GoDuration.parsePrometheus(duration) / GoDuration.MILLISECOND;
    }

    private static Matcher match(Pattern pattern, String line) {
        Matcher m = pattern.matcher(line);
        if (!m.matches()) {
            throw new IllegalArgumentException("cannot read " + line);
        }
        return m;
    }
}
