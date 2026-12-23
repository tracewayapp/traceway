package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The metric and label names a query writes, so that a stored name is shown the way the query refers to it: a query that
 * groups by {@code host_name} gets the tag {@code host.name} back as {@code host_name}, one that writes
 * <code>{"host.name"="a"}</code> keeps the dot.
 */
public final class MetricNames {
    private final Set<String> metrics = new HashSet<>();
    private final Set<String> labels = new HashSet<>();

    static MetricNames of(Expr expr) {
        MetricNames names = new MetricNames();
        expr.walk(names::add);
        return names;
    }

    private void add(Expr node) {
        switch (node) {
            case Expr.VectorSelector selector -> addMatchers(selector.matchers);
            case Expr.Aggregate aggregate -> labels.addAll(aggregate.grouping);
            case Expr.Binary binary when binary.matching != null -> {
                labels.addAll(binary.matching.labels);
                labels.addAll(binary.matching.include);
            }
            case Expr.Call call -> {
                for (int i = 0; i < call.args.size(); i++) {
                    if (call.args.get(i) instanceof Expr.StringLiteral text && isLabelArgument(call.function.name(), i)) {
                        labels.add(text.value);
                    }
                }
            }
            default -> { }
        }
    }

    /** The other text arguments, such as the replacement of label_replace or the separator of label_join, are no names. */
    private static boolean isLabelArgument(String function, int i) {
        return switch (function) {
            case "label_replace" -> i == 1 || i == 3;
            case "label_join" -> i == 1 || i >= 3;
            case "sort_by_label", "sort_by_label_desc" -> i >= 1;
            default -> false;
        };
    }

    void addMatchers(Collection<Matcher> matchers) {
        for (Matcher matcher : matchers) {
            if (!matcher.name().equals(Labels.METRIC_NAME)) {
                labels.add(matcher.name());
            } else if (matcher.type() == Matcher.Type.EQUAL) {
                metrics.add(matcher.value());
            }
        }
    }

    void addLabel(String name) {
        labels.add(name);
    }

    String metricName(String stored) {
        String escaped = escape(stored, true);
        return !escaped.equals(stored) && metrics.contains(escaped) && !metrics.contains(stored) ? escaped : stored;
    }

    /**
     * The names a stored tag is shown under: escaped when the query writes only the escaped form, both when it writes both
     * (a dashboard filter on host.name added to a query that groups by host_name), else as stored.
     */
    List<String> labelNames(String key) {
        String escaped = escape(key, false);
        if (escaped.equals(key) || !labels.contains(escaped)) {
            return List.of(key);
        }
        return labels.contains(key) ? List.of(key, escaped) : List.of(escaped);
    }

    /**
     * Prometheus' underscore escaping: every character a classic metric or label name cannot hold becomes one underscore, so
     * {@code http.server.duration} is also reachable as {@code http_server_duration}. One character always becomes one,
     * which is what lets storage look for an escaped label with a pattern.
     */
    static String escape(String name, boolean metric) {
        StringBuilder out = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i += Character.charCount(name.codePointAt(i))) {
            char c = name.charAt(i);
            boolean allowed = c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' && i > 0
                || metric && c == ':';
            out.append(allowed ? c : '_');
        }
        return out.toString();
    }

    /** Whether a metric name a client wrote, as stored or escaped, names the stored metric. */
    public static boolean matches(String stored, String asked) {
        return stored.equals(asked) || escape(stored, true).equals(asked);
    }

    /** Whether a {@code __name__} matcher accepts a stored name in either spelling. A negative one excludes both. */
    static boolean accepts(Matcher matcher, String stored) {
        String escaped = escape(stored, true);
        return switch (matcher.type()) {
            case EQUAL, REGEXP -> matcher.matches(stored) || matcher.matches(escaped);
            case NOT_EQUAL, NOT_REGEXP -> matcher.matches(stored) && matcher.matches(escaped);
        };
    }
}
