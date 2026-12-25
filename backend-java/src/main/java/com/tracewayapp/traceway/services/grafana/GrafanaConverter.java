package com.tracewayapp.traceway.services.grafana;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.logql.LogQuery;
import com.tracewayapp.traceway.query.promql.parser.ValueType;
import com.tracewayapp.traceway.query.promquery.PromQuery;
import com.tracewayapp.traceway.services.dashboards.Definitions;
import com.tracewayapp.traceway.services.grafana.GrafanaDocument.Panel;
import com.tracewayapp.traceway.services.grafana.GrafanaDocument.Target;
import com.tracewayapp.traceway.services.metrics.widget.WidgetQueries;
import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.util.Strings;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.core.JacksonException;

/**
 * Turns a Grafana export into widgets, as far as they correspond: Prometheus, Loki and Tempo metric queries are kept as
 * query sources, and everything lost or approximated is named in a warning.
 */
public final class GrafanaConverter {
    public record Converted(String name, String description, List<Widget> widgets, List<String> warnings) {}

    /** Why a Tempo target has no source. */
    static final class SkippedException extends Exception {
        SkippedException(String message) {
            super(message, null, false, false);
        }
    }

    private static final Map<String, String> WIDGET_TYPES = Map.ofEntries(
            Map.entry("timeseries", "line_chart"), Map.entry("graph", "line_chart"), Map.entry("stat", "single_value"),
            Map.entry("singlestat", "single_value"), Map.entry("gauge", "gauge"), Map.entry("bargauge", "gauge"),
            Map.entry("barchart", "bar_chart"), Map.entry("bar chart", "bar_chart"), Map.entry("table", "table"),
            Map.entry("table-old", "table"), Map.entry("piechart", "bar_chart"), Map.entry("state-timeline", "line_chart"));

    private static final Map<String, String> UNITS = Map.ofEntries(
            Map.entry("percent", "%"), Map.entry("percentunit", "%"), Map.entry("bytes", "By"), Map.entry("decbytes", "By"),
            Map.entry("deckbytes", "KiBy"), Map.entry("decmbytes", "MiBy"), Map.entry("decgbytes", "GiBy"),
            Map.entry("seconds", "s"), Map.entry("s", "s"), Map.entry("ms", "ms"), Map.entry("ns", "ns"),
            Map.entry("ops", "ops"), Map.entry("reqps", "req/s"), Map.entry("short", ""), Map.entry("none", ""));

    private record FieldConfig(Defaults defaults) {
        private record Defaults(String unit) {}
    }

    private final Variables variables;
    private final List<String> warnings = new ArrayList<>();

    private GrafanaConverter(Variables variables) {
        this.variables = variables;
    }

    /** @throws IOException when the text is not a Grafana dashboard */
    public static Converted convert(RawJson raw) {
        GrafanaDocument root = RawJson.decode(raw, GrafanaDocument.class).root();
        GrafanaConverter converter = new GrafanaConverter(Variables.of(root));
        List<Panel> panels = new ArrayList<>();
        flatten(root.panels(), panels);
        if (panels.isEmpty()) {
            converter.warnings.add("No panels found. Export the dashboard in Grafana’s Classic JSON format.");
        }
        List<Widget> widgets = new ArrayList<>();
        for (Panel panel : panels) {
            Widget widget = converter.convert(panel);
            if (widget != null) {
                widgets.add(widget);
            }
        }
        String name = Strings.trimSpace(root.title());
        return new Converted(name.isEmpty() ? "Imported dashboard" : name, Strings.trimSpace(root.description()),
                Definitions.withIds(widgets), converter.warnings);
    }

    /** The panels of a row stand where the row stood. */
    private static void flatten(List<Panel> panels, List<Panel> out) {
        for (Panel p : Variables.orEmpty(panels)) {
            if (p == null) {
                out.add(new Panel("", "", "", null, null, null, null, null));
            } else if (p.type().equals("row")) {
                flatten(p.panels(), out);
            } else {
                out.add(p);
            }
        }
    }

    private Widget convert(Panel panel) {
        String title = Strings.trimSpace(panel.title());
        String label = title.isEmpty() ? "untitled panel" : "panel " + Quoting.quote(title);
        String widgetType = WIDGET_TYPES.get(panel.type());
        if (widgetType == null) {
            warnings.add("Skipped " + label + ": unsupported panel type " + Quoting.quote(panel.type()) + ".");
            return null;
        }
        if (panel.type().equals("piechart")) {
            warnings.add("Converted " + label + " from a pie chart to a bar chart.");
        }
        List<Map<String, Object>> sources = new ArrayList<>();
        for (Target target : Variables.orEmpty(panel.targets())) {
            Map<String, Object> source = target == null || target.hide() ? null : convert(target, panel, label);
            if (source != null) {
                sources.add(source);
            }
        }
        if (sources.isEmpty()) {
            warnings.add("Skipped " + label + ": no convertible queries.");
            return null;
        }
        if (widgetType.equals("single_value") || widgetType.equals("gauge")) {
            for (Map<String, Object> s : sources) {
                s.replace("aggregation", "avg", "last");
            }
        }
        int width = panel.gridPos() == null ? 0 : panel.gridPos().w();
        int height = panel.gridPos() == null ? 0 : panel.gridPos().h();
        Map<String, Object> config = new TreeMap<>(Map.of("sources", sources,
                "colSpan", width >= 16 ? 3 : width >= 10 ? 2 : 1, "size", height >= 12 ? "lg" : height >= 8 ? "md" : "sm"));
        String unit = unit(panel.fieldConfig());
        if (!unit.isEmpty()) {
            config.put("unit", unit);
        }
        return new Widget("", title.isEmpty() ? "Untitled" : title, widgetType, RawJson.of(config));
    }

    private static String unit(RawJson fieldConfig) {
        if (fieldConfig == null) {
            return "";
        }
        try {
            FieldConfig config = RawJson.decode(fieldConfig, FieldConfig.class);
            String unit = config.defaults() == null ? "" : config.defaults().unit();
            return UNITS.getOrDefault(unit, unit);
        } catch (JacksonException e) {
            return "";
        }
    }

    /** The source of one target, null when it has none. */
    private Map<String, Object> convert(Target target, Panel panel, String label) {
        String datasource = variables.datasource(target.datasource(), panel.datasource());
        boolean unnamed = datasource.isEmpty() || datasource.equals("mixed");
        if (datasource.equals("tempo") || unnamed && "traceql".equals(Variables.text(target.queryType()))) {
            return convertTempo(target, label);
        }
        String query = Strings.trimSpace(target.expr());
        if (query.isEmpty()) {
            return null;
        }
        boolean loki = datasource.equals("loki");
        if (!datasource.isEmpty() && !loki && !datasource.equals("prometheus")) {
            warnings.add("Skipped a query of " + label + ": only Prometheus, Loki and Tempo queries can be converted.");
            return null;
        }
        String problem = problem(query, loki);
        if (problem != null && fits(query)) {
            Variables.Rewritten rewritten = variables.rewriteMatchers(query);
            boolean changed = !rewritten.dropped().isEmpty() || !rewritten.pinned().isEmpty();
            if (changed && fits(rewritten.query()) && problem(rewritten.query(), loki) == null) {
                warnAboutVariables(rewritten, label);
                query = rewritten.query();
                problem = null;
            }
        }
        if (problem == null) {
            Map<String, Object> source = new TreeMap<>(
                    Map.of("type", loki ? WidgetQueries.LOGQL : WidgetQueries.PROMQL, "query", query));
            String legend = label(target.legendFormat());
            if (!legend.isEmpty()) {
                source.put("label", legend);
            }
            return source;
        }
        if (loki) {
            warnings.add("Skipped a Loki query of " + label + ": " + problem + ".");
            return null;
        }
        warnings.add("Unwrapped a query of " + label + " into a metric source: " + problem + ".");
        return MetricFallback.convert(query, target.legendFormat(), label, warnings);
    }

    private void warnAboutVariables(Variables.Rewritten rewritten, String label) {
        if (!rewritten.pinned().isEmpty()) {
            warnings.add(pinned(rewritten.pinned(), label));
        }
        if (!rewritten.dropped().isEmpty()) {
            warnings.add("Dropped " + String.join(", ", rewritten.dropped()) + " from a query of " + label
                    + ": the query no longer filters on those variables and may show more data.");
        }
    }

    private static String pinned(List<String> matchers, String label) {
        return "Fixed " + String.join(", ", matchers) + " at the saved selection in " + label
                + ". Traceway has no dashboard variables.";
    }

    private Map<String, Object> convertTempo(Target target, String label) {
        TempoTarget.Source source;
        try {
            source = TempoTarget.convert(target, variables);
        } catch (SkippedException e) {
            warnings.add("Skipped a Tempo query of " + label + ": " + e.getMessage());
            return null;
        }
        if (!source.pinned().isEmpty()) {
            warnings.add(pinned(source.pinned(), label));
        }
        String step = Variables.text(target.step());
        if (!source.fields().containsKey("instant") && step != null && !Strings.trimSpace(step).isEmpty()) {
            warnings.add("The TraceQL query in " + label + " uses the dashboard interval instead of Grafana's step "
                    + Quoting.quote(step) + ".");
        }
        return source.fields();
    }

    /** A fixed series name; Grafana's automatic and templated legends are not one. */
    static String label(String legend) {
        String label = Strings.trimSpace(legend);
        return label.equals("__auto") || label.contains("{{") ? "" : label;
    }

    private static boolean fits(String query) {
        return Strings.utf8Length(query) <= PromQuery.MAX_QUERY_LENGTH;
    }

    /**
     * Why a query cannot be kept as a source, null when it can. A widget needs a number per series, so a query returning
     * a range vector, such as a table panel's raw {@code up[5m]}, is unwrapped like one that does not parse: keeping it
     * would fail the whole import when the dashboard is validated.
     */
    private static String problem(String query, boolean loki) {
        Duration interval = Duration.ofMinutes(1);
        Duration range = Duration.ofHours(1);
        try {
            if (loki) {
                LogQuery.parseDashboard(query, interval, range);
                return null;
            }
            ValueType type = PromQuery.parseDashboard(query, interval, range).type();
            return switch (type) {
                case VECTOR, SCALAR -> null;
                case MATRIX -> "the query returns a range vector, and a widget needs a number per series";
                default -> "the query returns a " + type + ", and a widget needs a number per series";
            };
        } catch (QueryError e) {
            return e.getMessage();
        }
    }
}
