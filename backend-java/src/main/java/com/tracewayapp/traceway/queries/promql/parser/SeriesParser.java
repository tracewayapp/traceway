package com.tracewayapp.traceway.queries.promql.parser;

import com.tracewayapp.traceway.queries.promql.SpecialValues;
import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.HistogramException;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;
import com.tracewayapp.traceway.queries.promql.histogram.Span;
import com.tracewayapp.traceway.queries.promql.parser.Grammar.Operands;
import com.tracewayapp.traceway.queries.promql.parser.Grammar.Symbol;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The productions of series descriptions, {@code up{job="api"} 0+1x5 _ {{schema:0 count:3}}}. */
final class SeriesParser {
    private final PromqlParser parser;
    private boolean hintSet;

    SeriesParser(PromqlParser parser) {
        this.parser = parser;
    }

    void reduce(int production, Symbol out, Operands in) {
        switch (production) {
            case 169 -> out.value = new ArrayList<SequenceValue>();
            case 170 -> out.value = joined(values(in.get(1)), values(in.get(3)));
            case 172 -> {
                parser.unexpected("series values", "");
                out.value = null;
            }
            case 173 -> out.value = List.of(SequenceValue.OMITTED);
            case 174 -> out.value = repeated(SequenceValue.OMITTED, (Long) in.get(3).value);
            case 175 -> out.value = List.of(SequenceValue.of((Double) in.get(1).value));
            // The value at time 0 comes on top of the repetitions.
            case 176 -> out.value = repeated(SequenceValue.of((Double) in.get(1).value), (Long) in.get(3).value + 1);
            case 177 -> out.value = growing((Double) in.get(1).value, (Double) in.get(2).value, (Long) in.get(4).value);
            case 178 -> out.value = List.of(SequenceValue.of((FloatHistogram) in.get(1).value, hintSet));
            case 179 -> out.value = repeated(SequenceValue.of((FloatHistogram) in.get(1).value, hintSet), (Long) in.get(3).value + 1);
            case 180 -> out.value = growing(in, false);
            case 181 -> out.value = growing(in, true);
            case 182 -> {
                if (!in.get(1).item.value().equals("stale")) {
                    parser.unexpected("series values", "number or \"stale\"");
                }
                out.value = SpecialValues.STALE;
            }
            case 185, 186 -> out.value = histogram(map(in.get(2)));
            case 187, 188 -> out.value = histogram(Map.of());
            case 189 -> merge(map(out), map(in.get(3)));
            case 191 -> parser.unexpected("histogram description", "histogram description key, e.g. buckets:[5 10 7]");
            case 192 -> out.value = entry("schema", in.get(3).value);
            case 193 -> out.value = entry("sum", in.get(3).value);
            case 194 -> out.value = entry("count", in.get(3).value);
            case 195 -> out.value = entry("z_bucket", in.get(3).value);
            case 196 -> out.value = entry("z_bucket_w", in.get(3).value);
            case 197 -> out.value = entry("custom_values", in.get(3).value);
            case 198 -> out.value = entry("buckets", in.get(3).value);
            case 199 -> out.value = entry("offset", in.get(3).value);
            case 200 -> out.value = entry("n_buckets", in.get(3).value);
            case 201 -> out.value = entry("n_offset", in.get(3).value);
            case 202 -> out.value = entry("counter_reset_hint", in.get(3).item.type());
            case 203, 204 -> out.value = in.get(2).value;
            case 205 -> buckets(out).add((Double) in.get(3).value);
            case 206 -> out.value = new ArrayList<>(List.of((Double) in.get(1).value));
            case 278 -> out.value = count(in.get(1).item);
            case 279 -> out.value = -(Long) in.get(2).value;
            default -> { }
        }
    }

    @SuppressWarnings("unchecked")
    static List<SequenceValue> values(Symbol symbol) {
        return symbol.value == null ? List.of() : (List<SequenceValue>) symbol.value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Symbol symbol) {
        return symbol.value == null ? new HashMap<>() : (Map<String, Object>) symbol.value;
    }

    @SuppressWarnings("unchecked")
    private static List<Double> buckets(Symbol symbol) {
        return (List<Double>) symbol.value;
    }

    private static List<SequenceValue> joined(List<SequenceValue> first, List<SequenceValue> second) {
        List<SequenceValue> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }

    private static List<SequenceValue> repeated(SequenceValue value, long times) {
        List<SequenceValue> out = new ArrayList<>();
        for (long i = 0; i < times; i++) {
            out.add(value);
        }
        return out;
    }

    private static List<SequenceValue> growing(double start, double step, long times) {
        List<SequenceValue> out = new ArrayList<>();
        double value = start;
        for (long i = 0; i <= times; i++) {
            out.add(SequenceValue.of(value));
            value += step;
        }
        return out;
    }

    private List<SequenceValue> growing(Operands in, boolean negative) {
        FloatHistogram current = (FloatHistogram) in.get(1).value;
        FloatHistogram step = (FloatHistogram) in.get(3).value;
        List<SequenceValue> out = new ArrayList<>();
        out.add(SequenceValue.of(current, hintSet));
        for (long i = 0; i < (Long) in.get(5).value; i++) {
            if (current.schema() > step.schema()) {
                parser.errorAtToken("error combining histograms: cannot merge from schema " + step.schema() + " to " + current.schema());
                return null;
            }
            current = current.copy();
            try {
                if (negative) {
                    current.subtract(step);
                } else {
                    current.add(step);
                }
            } catch (HistogramException e) {
                parser.errorAtToken(e.getMessage());
                return out;
            }
            out.add(SequenceValue.of(current, hintSet));
        }
        return out;
    }

    private static Map<String, Object> entry(String key, Object value) {
        Map<String, Object> map = new HashMap<>();
        map.put(key, value);
        return map;
    }

    private void merge(Map<String, Object> into, Map<String, Object> other) {
        other.forEach((key, value) -> {
            if (into.putIfAbsent(key, value) != null) {
                parser.error(PositionRange.ZERO, "duplicate key \"" + key + "\" in histogram");
            }
        });
    }

    private long count(Item item) {
        try {
            return Long.parseUnsignedLong(item.value());
        } catch (NumberFormatException e) {
            parser.error(item.range(), "invalid repetition in series values: strconv.ParseUint: parsing "
                + GoStrings.quote(item.value()) + ": invalid syntax");
            return 0;
        }
    }

    private FloatHistogram histogram(Map<String, Object> keys) {
        hintSet = keys.containsKey("counter_reset_hint");
        ResetHint hint = ResetHint.UNKNOWN;
        if (hintSet) {
            hint = switch ((TokenType) keys.get("counter_reset_hint")) {
                case COUNTER_RESET -> ResetHint.RESET;
                case NOT_COUNTER_RESET -> ResetHint.NOT_RESET;
                case GAUGE_TYPE -> ResetHint.GAUGE;
                default -> ResetHint.UNKNOWN;
            };
        }
        double[] positive = numbers(keys.get("buckets"));
        double[] negative = numbers(keys.get("n_buckets"));
        return new FloatHistogram(hint, (int) number(keys, "schema"),
            number(keys, "z_bucket_w"), number(keys, "z_bucket"), number(keys, "count"), number(keys, "sum"),
            span(keys, "offset", positive), positive, span(keys, "n_offset", negative), negative,
            numbers(keys.get("custom_values")));
    }

    private static double number(Map<String, Object> keys, String key) {
        return keys.get(key) instanceof Number n ? n.doubleValue() : 0;
    }

    private static Span[] span(Map<String, Object> keys, String key, double[] buckets) {
        return buckets == null || buckets.length == 0 ? null
            : new Span[] {new Span((int) number(keys, key), buckets.length)};
    }

    @SuppressWarnings("unchecked")
    private static double[] numbers(Object list) {
        return list == null ? null : ((List<Double>) list).stream().mapToDouble(Double::doubleValue).toArray();
    }
}
