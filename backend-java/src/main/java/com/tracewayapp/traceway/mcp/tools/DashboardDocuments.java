package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.JsonReadException;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.SegmentJson;

import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoQuote;
import com.tracewayapp.traceway.util.GoStrings;
import java.util.List;
import java.util.Map;

/**
 * Checks dashboard documents before they are imported, so the caller learns which widget is wrong. Settings it does not
 * know are left to the server, which has the last word.
 */
final class DashboardDocuments {
    private static final int MAX_BYTES = 5 << 20;
    private static final int MAX_NAME = 100;
    private static final int MAX_WIDGETS = 100;
    private static final int MAX_CONFIG_BYTES = 32 << 10;
    private static final List<String> WIDGET_TYPES = List.of("line_chart", "area_chart", "stacked_area", "bar_chart",
            "single_value", "gauge", "table", "rating_bar", "breakdown_table");
    private static final List<String> METRIC_ONLY = List.of("rating_bar", "breakdown_table");
    private static final List<String> QUERY_LANGUAGES = List.of("promql", "logql", "traceql");

    private DashboardDocuments() {}

    /** Go declares these without a name, which its errors leave blank. */
    @GoStruct("")
    record Document(long schemaVersion, String name, String description, @Nullable List<Widget> widgets) {}

    @GoStruct("")
    record Widget(String id, String title, String widgetType, @Nullable RawJson config) {}

    @GoStruct("")
    record Config(@Nullable List<Source> sources) {}

    @GoStruct("")
    record Source(String type, String name, String query, String aggregation, Map<String, String> tagFilters, String groupBy,
            boolean instant, boolean complement) {}

    /** The problem with a document or a bundle of documents, or null. */
    static String problem(Map<String, Object> data, String mode) {
        if (!mode.equals("create") && !mode.equals("upsert")) {
            return "mode must be create or upsert";
        }
        if (data == null) {
            return "dashboard data must be a JSON object";
        }
        if (GoJson.encode(data).length > MAX_BYTES) {
            return "dashboard data exceeds 5 MiB";
        }
        List<?> documents = List.of(data);
        if (data.containsKey("dashboards")) {
            if (!Double.valueOf(1).equals(data.get("schemaVersion"))) {
                return "bundle schemaVersion must be 1";
            }
            if (!(data.get("dashboards") instanceof List<?> bundle) || bundle.isEmpty()) {
                return "dashboards must be a nonempty array";
            }
            documents = bundle;
        }
        for (int i = 0; i < documents.size(); i++) {
            String problem = documentProblem(GoJson.encode(documents.get(i)));
            if (problem != null) {
                return "dashboard " + (i + 1) + ": " + problem;
            }
        }
        return null;
    }

    private static String documentProblem(byte[] json) {
        Document document;
        try {
            document = SegmentJson.decode(json, Document.class);
        } catch (JsonReadException e) {
            return "invalid document: " + e.getMessage();
        }
        if (document == null) {
            return "name must contain 1 to 100 characters";
        }
        if (document.schemaVersion != 0 && document.schemaVersion != 1) {
            return "unsupported schemaVersion " + document.schemaVersion;
        }
        String name = GoStrings.trimSpace(document.name);
        if (name.isEmpty() || GoFormat.runeCount(name) > MAX_NAME) {
            return "name must contain 1 to 100 characters";
        }
        if (document.widgets == null || document.widgets.size() > MAX_WIDGETS) {
            return "widgets must be an array of at most 100 widgets (use [] for an empty dashboard)";
        }
        for (int i = 0; i < document.widgets.size(); i++) {
            String problem = widgetProblem(document.widgets.get(i));
            if (problem != null) {
                return "widget " + (i + 1) + " " + problem;
            }
        }
        return null;
    }

    private static String widgetProblem(Widget widget) {
        if (GoStrings.trimSpace(widget.title).isEmpty()) {
            return "needs a title";
        }
        if (!WIDGET_TYPES.contains(widget.widgetType)) {
            return "has unsupported widgetType " + GoQuote.quote(widget.widgetType);
        }
        if (widget.config != null && widget.config.bytes().length > MAX_CONFIG_BYTES) {
            return "config exceeds 32 KiB";
        }
        List<Source> sources = sources(widget.config);
        if (sources.isEmpty()) {
            return "needs config.sources with at least one metric";
        }
        for (int i = 0; i < sources.size(); i++) {
            String problem = sourceProblem(sources.get(i), widget.widgetType);
            if (problem != null) {
                return "source " + (i + 1) + problem;
            }
        }
        return null;
    }

    private static List<Source> sources(RawJson config) {
        try {
            Config read = config == null ? null : SegmentJson.decode(config.bytes(), Config.class);
            return read == null || read.sources == null ? List.of() : read.sources;
        } catch (JsonReadException e) {
            return List.of();
        }
    }

    private static String sourceProblem(Source source, String widgetType) {
        if (QUERY_LANGUAGES.contains(source.type)) {
            if (METRIC_ONLY.contains(widgetType)) {
                return ": " + widgetType + " widgets take metric sources only";
            }
            return GoStrings.trimSpace(source.query).isEmpty() ? ": a " + source.type + " source needs a query" : null;
        }
        if (!source.type.equals("metric") || GoStrings.trimSpace(source.name).isEmpty()) {
            return " needs type metric and a name, or type promql, logql or traceql and a query";
        }
        if (!source.aggregation.isEmpty() && !MetricTools.AGGREGATIONS.contains(source.aggregation)) {
            return ": unsupported aggregation " + GoQuote.quote(source.aggregation) + "; use one of "
                    + String.join(", ", MetricTools.AGGREGATIONS);
        }
        return null;
    }
}
