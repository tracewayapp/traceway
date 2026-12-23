package com.tracewayapp.traceway.dashboards.grafana;

import com.tracewayapp.traceway.dashboards.grafana.GrafanaConverter.SkippedException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.queries.tracequery.TraceQuery;
import com.tracewayapp.traceway.queries.widget.WidgetQueries;
import com.tracewayapp.traceway.util.GoStrings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Keeps a Tempo panel's TraceQL metrics query as a traceql source. A search, or a query builder target, finds traces,
 * which a widget cannot draw.
 */
final class TempoTarget {
    private static final String NO_METRICS = "TraceQL: a widget needs a metrics query";

    /** {@code pinned} are the variables fixed at their saved selection. */
    record Source(Map<String, Object> fields, List<String> pinned) {}

    private TempoTarget() {}

    static Source convert(GrafanaDocument.Target target, Variables variables) throws SkippedException {
        String queryType = optionalText(target.queryType());
        String query = optionalText(target.query());
        if (queryType == null || query == null || !(queryType.isEmpty() || queryType.equals("traceql"))) {
            throw new SkippedException("only TraceQL queries written as text can be converted.");
        }
        String mode = optionalText(target.metricsQueryType());
        if (mode == null || !(mode.isEmpty() || mode.equals("range") || mode.equals("instant"))) {
            throw new SkippedException("expected range or instant mode.");
        }
        query = GoStrings.trimSpace(query);
        if (query.isEmpty()) {
            throw new SkippedException("no TraceQL text.");
        }
        List<String> pinned = new ArrayList<>();
        String bound = bind(query, variables, pinned);
        if (Variables.REFERENCE.matcher(bound).find()) {
            throw new SkippedException("unresolved dashboard variable.");
        }
        String problem = WidgetQueries.validate(WidgetQueries.TRACEQL, bound);
        if (problem.startsWith(NO_METRICS)) {
            throw new SkippedException("it searches traces, and a widget charts TraceQL metrics queries only.");
        }
        if (!problem.isEmpty()) {
            throw new SkippedException(problem.substring(problem.indexOf(": ") + 2) + ".");
        }
        Map<String, Object> fields = new TreeMap<>(Map.of("type", WidgetQueries.TRACEQL, "query", bound));
        if (mode.equals("instant")) {
            fields.put("instant", true);
        }
        String label = GrafanaConverter.label(target.legendFormat());
        if (!label.isEmpty()) {
            fields.put("label", label);
        }
        return new Source(fields, pinned);
    }

    /** Empty when absent, null when it is not text. */
    private static String optionalText(RawJson raw) {
        return raw == null ? "" : Variables.text(raw);
    }

    private static String bind(String query, Variables variables, List<String> pinned) throws SkippedException {
        String tooLong = "the query exceeds " + TraceQuery.MAX_QUERY_LENGTH + " bytes.";
        if (GoStrings.utf8Length(query) > TraceQuery.MAX_QUERY_LENGTH) {
            throw new SkippedException(tooLong);
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < query.length(); ) {
            char c = query.charAt(i);
            if (c != '"' && c != '`') {
                out.append(c);
                i++;
                continue;
            }
            int end = QuotedText.end(query, i);
            String operand = query.substring(i, end);
            if (operand.length() < 2 || operand.charAt(operand.length() - 1) != c) {
                throw new SkippedException("unterminated string.");
            }
            if (Variables.REFERENCE.matcher(operand).find()) {
                String reference = operand.substring(1, operand.length() - 1);
                operand = variables.operand(reference, GoStrings.trimSpace(query.substring(0, i)));
                if (operand == null) {
                    throw new SkippedException("it uses an embedded variable or a variable without a saved selection."
                            + " Traceway has no dashboard variables.");
                }
                pinned.add(reference);
            }
            out.append(operand);
            i = end;
            if (out.length() > TraceQuery.MAX_QUERY_LENGTH) {
                throw new SkippedException(tooLong);
            }
        }
        String bound = out.toString();
        if (GoStrings.utf8Length(bound) > TraceQuery.MAX_QUERY_LENGTH) {
            throw new SkippedException(tooLong);
        }
        return bound;
    }
}
