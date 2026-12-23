package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.text.GoStrings;
import com.tracewayapp.traceway.telemetry.store.AttributeText;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * compare(): counts, for the selected spans and for the others, how many hold each value of each attribute and how many hold
 * the attribute at all.
 */
final class SpanComparison {
    static final String TYPE = "__meta_type";
    private static final int MAX_ATTRIBUTES = 100;
    /** A value that is not tracked still counts towards the total of its attribute. */
    static final int MAX_VALUES = 100;

    /** By their names in the result. The other intrinsics differ for every span, are measures, or belong to the whole trace. */
    private static final Map<String, Intrinsic> INTRINSICS = new LinkedHashMap<>();

    static {
        INTRINSICS.put("span:name", Intrinsic.NAME);
        INTRINSICS.put("span:status", Intrinsic.STATUS);
        INTRINSICS.put("span:statusMessage", Intrinsic.STATUS_MESSAGE);
        INTRINSICS.put("span:kind", Intrinsic.KIND);
        INTRINSICS.put("instrumentation:name", Intrinsic.SCOPE_NAME);
        INTRINSICS.put("instrumentation:version", Intrinsic.SCOPE_VERSION);
    }

    private record Side(String side, String attribute) {}

    private final SpanMetric.Comparison comparison;
    private final MetricGrid grid;
    private final Interruption interruption;
    private final Set<String> attributes = new HashSet<>();
    private final Map<Side, Map<String, Long>> spansByValue = new HashMap<>();

    SpanComparison(SpanMetric.Comparison comparison, MetricGrid grid, Interruption interruption) {
        this.comparison = comparison;
        this.grid = grid;
        this.interruption = interruption;
    }

    void observe(TraceSpan span, int point) {
        interruption.check("span comparison");
        SelectedSpan selected = SelectedSpan.of(span);
        boolean isSelected = selected.matching(comparison.selection()) != null
            && (comparison.window() == null || comparison.window().contains(span.start()));
        String side = isSelected ? "selection" : "baseline";
        INTRINSICS.forEach((name, intrinsic) -> {
            TraceValue value = selected.value(intrinsic);
            if (!(value instanceof TraceValue.Text(String text) && text.isEmpty())) {
                count(new Side(side, name), value, point);
            }
        });
        attributesOf(span).forEach((name, value) -> count(new Side(side, name), value, point));
    }

    /** The attributes of a span in the order they appear, each with the value the evaluator reads. */
    private Map<String, TraceValue> attributesOf(TraceSpan span) {
        Map<String, AnyValue> found = new LinkedHashMap<>();
        collect("span.", span.otlp().getAttributesList(), found);
        collect("resource.", span.resource().getAttributesList(), found);
        collect("instrumentation.", span.scope().getAttributesList(), found);
        Map<String, TraceValue> values = new LinkedHashMap<>();
        found.forEach((name, value) -> values.put(name, name.equals("resource." + TraceSpan.SERVICE_NAME)
            ? span.resourceAttribute(TraceSpan.SERVICE_NAME) : TraceValue.of(value)));
        return values;
    }

    private void collect(String prefix, List<KeyValue> source, Map<String, AnyValue> found) {
        for (KeyValue attribute : source) {
            String name = prefix + attribute.getKey();
            boolean isKnown = attributes.contains(name);
            boolean isEmpty = attribute.getValue().getValueCase() == AnyValue.ValueCase.VALUE_NOT_SET;
            if (attribute.getKey().equals(AttributeText.DEBUG_IDS) || !isKnown && (isEmpty || attributes.size() >= MAX_ATTRIBUTES)) {
                continue;
            }
            attributes.add(name);
            found.put(name, attribute.getValue());
        }
    }

    private void count(Side side, TraceValue value, int point) {
        if (value.isMissing()) {
            return;
        }
        Map<String, Long> counts = spansByValue.get(side);
        if (counts == null) {
            if (!attributes.contains(side.attribute) && attributes.size() >= MAX_ATTRIBUTES) {
                return;
            }
            attributes.add(side.attribute);
            counts = new HashMap<>();
            spansByValue.put(side, counts);
        }
        grid.cell(labels(side.side + "_total", side.attribute, TraceValue.MISSING), point).count();
        if (value instanceof TraceValue.Many) {
            return;
        }
        String key = value.key();
        if (!counts.containsKey(key) && counts.size() >= MAX_VALUES) {
            return;
        }
        grid.cell(labels(side.side, side.attribute, value), point).count();
        counts.merge(key, 1L, Long::sum);
    }

    static List<SpanLabel> labels(String type, String attribute, TraceValue value) {
        return List.of(new SpanLabel(TYPE, new TraceValue.Text(type)), new SpanLabel(attribute, value));
    }

    /** The totals, and for each side and attribute the values most spans hold. */
    List<MetricGrid.Row> rows() {
        Map<Side, Set<String>> kept = new HashMap<>();
        spansByValue.forEach((side, counts) -> kept.put(side, topValues(counts)));
        return grid.rows().values().stream().filter(row -> {
            SpanLabel label = row.labels().get(1);
            Side side = new Side(row.labels().getFirst().value().text(), label.name());
            return label.value().isMissing() || kept.getOrDefault(side, Set.of()).contains(label.value().key());
        }).toList();
    }

    private Set<String> topValues(Map<String, Long> counts) {
        return counts.entrySet().stream()
            .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry::getKey, GoStrings::compare))
            .limit(comparison.topValues()).map(Map.Entry::getKey).collect(Collectors.toSet());
    }
}
