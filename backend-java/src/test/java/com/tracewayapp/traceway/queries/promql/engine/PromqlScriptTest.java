package com.tracewayapp.traceway.queries.promql.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.tracewayapp.traceway.queries.promql.SpecialValues;
import com.tracewayapp.traceway.queries.promql.engine.Script.Entry;
import com.tracewayapp.traceway.queries.promql.engine.Script.Eval;
import com.tracewayapp.traceway.queries.promql.engine.Script.Expectation;
import com.tracewayapp.traceway.queries.promql.engine.Script.Expected;
import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.Span;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.PromqlParser;
import com.tracewayapp.traceway.queries.promql.parser.SequenceValue;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** Runs the test scripts of Prometheus against the engine, under the options Prometheus runs them with. */
class PromqlScriptTest {
    private static final List<String> SCRIPTS = List.of(
        "aggregators", "at_modifier", "collision", "duration_expression", "extended_vectors", "fill-modifier", "functions",
        "histograms", "info", "limit", "literals", "name_label_dropping", "native_histograms", "operators",
        "range_queries", "selectors", "staleness", "start_timestamps", "subquery", "trig_functions", "type_and_unit",
        "unquoted_utf8_names");
    private static final long MINUTE = 60_000;
    private static final double TOLERANCE = 0.000001;
    private static final Pattern CONTEXT_FUNCTIONS = Pattern.compile("(start|end|range|step)\\(\\)");
    private static final Set<String> TIME_DEPENDENT = Set.of(
        "days_in_month", "day_of_month", "day_of_week", "day_of_year", "end", "hour", "minute", "month", "year",
        "predict_linear", "range", "start", "step", "time", "timestamp");

    private final Engine engine = new Engine(new EngineOptions(10_000, range -> MINUTE, true, false, true));

    @TestFactory
    Stream<DynamicContainer> scripts() {
        return SCRIPTS.stream().map(name -> DynamicContainer.dynamicContainer(name, tests(name)));
    }

    private Stream<DynamicTest> tests(String name) {
        Script script = new Script(read("promqltest/" + name + ".test"));
        ScriptStorage[] storage = {new ScriptStorage()};
        List<DynamicTest> tests = new ArrayList<>();
        for (Script.Command command : script.commands) {
            switch (command) {
                case Script.Clear clear -> storage[0] = new ScriptStorage();
                case Script.Load load -> {
                    // Tests run once all are listed, when what is loaded after them must not show.
                    storage[0] = storage[0].copy();
                    load(load, storage[0]);
                }
                case Eval eval -> {
                    ScriptStorage current = storage[0];
                    tests.add(DynamicTest.dynamicTest("line " + eval.line + ": " + eval.query, () -> run(eval, current)));
                }
            }
        }
        return tests.stream();
    }

    private static String read(String resource) {
        try (InputStream in = PromqlScriptTest.class.getResourceAsStream(resource)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void load(Script.Load load, ScriptStorage storage) {
        ClassicToNative classic = new ClassicToNative();
        load.series().forEach((metric, loaded) -> {
            for (int i = 0; i < loaded.values().size(); i++) {
                SequenceValue value = loaded.values().get(i);
                if (value.omitted()) {
                    continue;
                }
                long time = i * load.gap();
                Long start = loaded.starts() == null ? null : loaded.starts().get(i);
                storage.append(metric, time, value.value(), value.histogram(), start == null ? 0 : time + start);
                if (load.withNative() && value.histogram() == null) {
                    classic.add(metric, time, value.value());
                }
            }
        });
        classic.appendTo(storage);
    }

    private void run(Eval eval, ScriptStorage storage) {
        if (eval.range) {
            Engine.Result result = attempt(eval, eval.query, () ->
                engine.range(parse(eval.query), eval.start, eval.end, eval.step, 5 * MINUTE, storage, timeout()));
            if (result != null) {
                checkAnnotations(eval, eval.query, result.annotations());
                compare(eval, result.value());
            }
            return;
        }
        runInstant(eval, eval.query, eval.at, storage);
        String fixed = fixedAt(eval.query, eval.at);
        if (fixed != null) {
            long at = eval.at;
            for (long time : at == 0 ? new long[] {-1000, 0, 1000} : new long[] {-10 * at, 0, at / 5, at, 10 * at}) {
                runInstant(eval, fixed, time, storage);
            }
        }
    }

    private static Expr parse(String query) {
        return PromqlParser.parse(query, Script.PARSER);
    }

    private static Interruption timeout() {
        return Interruption.after(Duration.ofSeconds(100));
    }

    /** The query with every selector pinned to a time, or null when that changes its meaning. */
    private static String fixedAt(String query, long time) {
        Expr expr = parse(query);
        boolean[] dependent = {false};
        ExprPath.walk(expr, (node, path) -> {
            if (path.stream().anyMatch(p -> p instanceof Expr.Subquery s && s.timestamp != null)) {
                return;
            }
            switch (node) {
                case Expr.VectorSelector v when v.timestamp == null -> v.timestamp = time;
                case Expr.Subquery s when s.timestamp == null -> s.timestamp = time;
                case Expr.Call call -> dependent[0] |= TIME_DEPENDENT.contains(call.function.name());
                default -> { }
            }
        });
        return dependent[0] ? null : expr.toString();
    }

    private void runInstant(Eval eval, String query, long time, ScriptStorage storage) {
        Engine.Result result =
            attempt(eval, query, () -> engine.instant(parse(query), time, 5 * MINUTE, storage, timeout()));
        if (result == null) {
            return;
        }
        checkAnnotations(eval, query, result.annotations());
        compare(eval, result.value());
        if (eval.instantOnly || CONTEXT_FUNCTIONS.matcher(query).find()) {
            return;
        }
        Engine.Result range =
            engine.range(parse(query), time - MINUTE, time + MINUTE, MINUTE, 5 * MINUTE, storage, timeout());
        if (eval.expects(Expectation.ORDERED)) {
            return;
        }
        List<Sample> vector = new ArrayList<>();
        for (Series series : ((QueryValue.Matrix) range.value()).series()) {
            for (int i = 0; i < series.floats().size(); i++) {
                if (series.floats().time(i) == time) {
                    vector.add(new Sample(series.metric(), time, series.floats().value(i), null, false));
                }
            }
            for (int i = 0; i < series.histograms().size(); i++) {
                if (series.histograms().time(i) == time) {
                    vector.add(new Sample(series.metric(), time, 0, series.histograms().value(i), false));
                }
            }
        }
        compare(eval, result.value() instanceof QueryValue.Scalar
            ? new QueryValue.Scalar(time, vector.getFirst().value()) : new QueryValue.Vector(vector));
    }

    /** The result, or null when the query failed as expected. */
    private static Engine.Result attempt(Eval eval, String query, java.util.function.Supplier<Engine.Result> run) {
        Engine.Result result;
        try {
            result = run.get();
        } catch (QueryException e) {
            if (!eval.expects(Expectation.FAIL)) {
                throw new AssertionError(query + ": " + e.getMessage(), e);
            }
            Expected expected = eval.expectations.get(Expectation.FAIL).getLast();
            assertTrue(expected.matches().test(e.getMessage()),
                () -> "expected error " + expected.text() + " but got " + e.getMessage());
            return null;
        }
        assertTrue(!eval.expects(Expectation.FAIL), () -> "expected an error from " + query);
        return result;
    }

    private static void checkAnnotations(Eval eval, String query, Annotations annotations) {
        Annotations.Messages messages = annotations.messages(query, 0, 0);
        checkAnnotations(eval, Expectation.WARN, Expectation.NO_WARN, messages.warnings());
        checkAnnotations(eval, Expectation.INFO, Expectation.NO_INFO, messages.infos());
    }

    private static void checkAnnotations(Eval eval, Expectation some, Expectation none, List<String> actual) {
        if (eval.expects(none)) {
            assertEquals(List.of(), actual);
        }
        if (!eval.expects(some)) {
            return;
        }
        assertTrue(!actual.isEmpty(), "expected an annotation");
        List<Expected> expected = eval.expectations.get(some);
        for (Expected e : expected) {
            assertTrue(actual.stream().anyMatch(e.matches()), () -> "no annotation " + e.text() + " in " + actual);
        }
        for (String a : actual) {
            assertTrue(expected.stream().anyMatch(e -> e.matches().test(a)), () -> "unexpected annotation " + a);
        }
    }

    private static void compare(Eval eval, QueryValue value) {
        switch (value) {
            case QueryValue.Text text -> assertEquals(eval.string, text.value());
            case QueryValue.Scalar scalar -> {
                assertTrue(eval.scalar != null, "unexpected scalar");
                assertClose(eval.scalar, scalar.value(), "scalar");
            }
            case QueryValue.Vector vector -> compare(eval, vector);
            case QueryValue.Matrix matrix -> compare(eval, matrix);
        }
    }

    private static void compare(Eval eval, QueryValue.Vector vector) {
        assertTrue(eval.scalar == null, "expected a scalar");
        Set<Labels> seen = new HashSet<>();
        int position = 0;
        for (Sample sample : vector.samples()) {
            position++;
            Entry entry = eval.series.get(sample.metric());
            if (entry == null) {
                fail("unexpected " + sample + ", expected " + eval.series.keySet());
            }
            if (eval.expects(Expectation.ORDERED)) {
                assertEquals(entry.position(), position, "position of " + sample.metric());
            }
            compare(entry.values().getFirst(), sample.value(), sample.histogram(), sample.metric());
            seen.add(sample.metric());
        }
        assertEquals(eval.series.keySet(), seen);
    }

    private static void compare(Eval eval, QueryValue.Matrix matrix) {
        assertTrue(eval.scalar == null, "expected a scalar");
        Set<Labels> seen = new HashSet<>();
        Labels previous = null;
        for (Series series : matrix.series()) {
            Labels metric = series.metric();
            assertTrue(previous == null || previous.compareTo(metric) <= 0, "series are not sorted");
            previous = metric;
            Entry entry = eval.series.get(metric);
            if (entry == null) {
                fail("unexpected " + series + ", expected " + eval.series.keySet());
            }
            seen.add(metric);
            int f = 0;
            int h = 0;
            for (int i = 0; i < entry.values().size(); i++) {
                SequenceValue expected = entry.values().get(i);
                long time = eval.start + i * eval.step;
                if (expected.omitted()) {
                    continue;
                }
                if (expected.histogram() == null) {
                    assertTrue(f < series.floats().size(), () -> "too few floats in " + series);
                    assertEquals(time, series.floats().time(f), () -> "time in " + series);
                    compare(expected, series.floats().value(f++), null, metric);
                } else {
                    assertTrue(h < series.histograms().size(), () -> "too few histograms in " + series);
                    assertEquals(time, series.histograms().time(h), () -> "time in " + series);
                    compare(expected, 0, series.histograms().value(h++), metric);
                }
            }
            assertEquals(f, series.floats().size(), () -> "floats of " + series);
            assertEquals(h, series.histograms().size(), () -> "histograms of " + series);
        }
        assertEquals(eval.series.keySet(), seen);
    }

    private static void compare(SequenceValue expected, double value, FloatHistogram histogram, Labels metric) {
        if (expected.histogram() == null) {
            assertTrue(histogram == null, () -> "expected a float for " + metric + " but got " + histogram);
            assertClose(expected.value(), value, metric.toString());
            return;
        }
        assertTrue(histogram != null, () -> "expected a histogram for " + metric + " but got " + value);
        FloatHistogram e = expected.histogram().copy().compact(0);
        FloatHistogram a = histogram.copy().compact(0);
        boolean same = e.schema() == a.schema() && close(e.count(), a.count()) && close(e.sum(), a.sum())
            && (!e.usesCustomBuckets() || java.util.Arrays.equals(e.customValues(), a.customValues()))
            && e.zeroThreshold() == a.zeroThreshold() && close(e.zeroCount(), a.zeroCount())
            && indexes(e.negativeSpans()).equals(indexes(a.negativeSpans())) && close(e.negativeBuckets(), a.negativeBuckets())
            && indexes(e.positiveSpans()).equals(indexes(a.positiveSpans())) && close(e.positiveBuckets(), a.positiveBuckets())
            && (!expected.hintSet() || e.hint() == a.hint());
        assertTrue(same, () -> metric + ": expected " + e + " " + e.hint() + " but got " + a + " " + a.hint());
    }

    private static List<Integer> indexes(Span[] spans) {
        List<Integer> indexes = new ArrayList<>();
        int index = 0;
        for (Span span : spans) {
            index += span.offset();
            for (int i = 0; i < span.length(); i++) {
                indexes.add(index++);
            }
        }
        return indexes;
    }

    private static boolean close(double[] a, double[] b) {
        if (a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (!close(a[i], b[i])) {
                return false;
            }
        }
        return true;
    }

    private static void assertClose(double expected, double actual, String what) {
        assertTrue(close(expected, actual), () -> what + ": expected " + expected + " but got " + actual);
    }

    private static boolean close(double a, double b) {
        if (SpecialValues.isStale(a) || SpecialValues.isStale(b)) {
            return SpecialValues.isStale(a) && SpecialValues.isStale(b);
        }
        if (Double.isNaN(a) && Double.isNaN(b) || a == b) {
            return true;
        }
        double sum = Math.abs(a) + Math.abs(b);
        double difference = Math.abs(a - b);
        return a == 0 || b == 0 || sum < Double.MIN_NORMAL
            ? difference < TOLERANCE * Double.MIN_NORMAL : difference / Math.min(sum, Double.MAX_VALUE) < TOLERANCE;
    }
}
