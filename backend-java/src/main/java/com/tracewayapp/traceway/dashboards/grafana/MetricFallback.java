package com.tracewayapp.traceway.dashboards.grafana;

import com.tracewayapp.traceway.util.GoQuote;
import com.tracewayapp.traceway.util.GoStrings;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Approximates a PromQL query that cannot be kept with a named metric, an aggregation, filters and a group. */
final class MetricFallback {
    private static final Pattern AGGREGATION =
            Pattern.compile("(sum|avg|max|min|count)\\s*(by\\s*\\(([^)]*)\\)\\s*)?\\(");
    private static final Pattern TRAILING_BY = Pattern.compile("\\)\\s*by\\s*\\(([^)]*)\\)\\s*\\z");
    private static final Pattern RATE = Pattern.compile("(rate|irate|increase|delta|deriv)\\s*\\(");
    private static final Pattern METRIC_NAME = Pattern.compile("[a-zA-Z_:][a-zA-Z0-9_:.]*");
    private static final Pattern MATCHER =
            Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)\\s*(=~|!~|!=|=)\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private MetricFallback() {}

    /** Null when no metric name can be found; {@code warnings} says what was lost either way. */
    static Map<String, Object> convert(String query, String legend, String panel, List<String> warnings) {
        String rest = query;
        String aggregation = "avg";
        String groupBy = "";
        while (true) {
            Matcher aggregate = AGGREGATION.matcher(rest);
            if (aggregate.lookingAt()) {
                aggregation = aggregate.group(1);
                if (aggregate.group(3) != null && !aggregate.group(3).isEmpty()) {
                    groupBy = firstLabel(aggregate.group(3));
                }
                rest = unwrap(rest, aggregate.end());
                Matcher trailing = TRAILING_BY.matcher(query);
                if (groupBy.isEmpty() && trailing.find()) {
                    groupBy = firstLabel(trailing.group(1));
                }
                continue;
            }
            Matcher rate = RATE.matcher(rest);
            if (!rate.lookingAt()) {
                break;
            }
            warnings.add("Approximated " + rate.group(1) + "() in " + panel + " with the " + aggregation
                    + " aggregation over time buckets.");
            rest = unwrap(rest, rate.end());
            int range = rest.lastIndexOf('[');
            if (range >= 0) {
                rest = rest.substring(0, range);
            }
        }
        rest = GoStrings.trimSpace(rest);
        Matcher name = METRIC_NAME.matcher(rest);
        if (!name.lookingAt()) {
            warnings.add("Skipped a query of " + panel + ": could not extract a metric name from " + GoQuote.quote(query)
                    + ".");
            return null;
        }
        Map<String, Object> source = new TreeMap<>(
                Map.of("type", "metric", "name", name.group(), "aggregation", aggregation));
        Map<String, String> filters = filters(rest, panel, warnings);
        if (!filters.isEmpty()) {
            source.put("tagFilters", filters);
        }
        if (!groupBy.isEmpty()) {
            source.put("groupBy", groupBy);
        }
        String label = GoStrings.trimSpace(legend);
        if (!label.isEmpty() && !label.contains("{{")) {
            source.put("label", label);
        }
        return source;
    }

    private static String unwrap(String s, int open) {
        String inner = GoStrings.trimSpace(s.substring(open));
        return inner.endsWith(")") ? inner.substring(0, inner.length() - 1) : inner;
    }

    private static Map<String, String> filters(String selector, String panel, List<String> warnings) {
        Map<String, String> filters = new TreeMap<>();
        int start = selector.indexOf('{');
        int end = start < 0 ? -1 : selector.indexOf('}', start);
        if (end < 0) {
            return filters;
        }
        Matcher m = MATCHER.matcher(selector.substring(start, end + 1));
        while (m.find()) {
            if (m.group(2).equals("=")) {
                filters.put(m.group(1), m.group(3));
            } else {
                warnings.add("Dropped the " + m.group(1) + m.group(2) + "\"" + m.group(3) + "\" matcher in " + panel
                        + ": only exact matches are supported.");
            }
        }
        return filters;
    }

    private static String firstLabel(String list) {
        for (String part : list.split(",")) {
            String label = GoStrings.trimSpace(part);
            if (!label.isEmpty()) {
                return label;
            }
        }
        return "";
    }
}
