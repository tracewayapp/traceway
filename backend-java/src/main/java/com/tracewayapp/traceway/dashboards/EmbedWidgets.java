package com.tracewayapp.traceway.dashboards;

import com.fasterxml.jackson.core.type.TypeReference;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.metrics.MetricQueryRequest;
import com.tracewayapp.traceway.metrics.MetricQueryRequest.Item;
import com.tracewayapp.traceway.queries.widget.WidgetQueries;
import com.tracewayapp.traceway.telemetry.histogram.HistogramAggregation;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** What a viewer of a shared dashboard sees of its widgets, and the queries the server runs for them. */
final class EmbedWidgets {
    private EmbedWidgets() {}

    /**
     * The fields of a source the page draws with. What a source queries (its metric, saved filters and threshold) stays on
     * the server: a saved filter can name an account other than the viewer's.
     */
    private record ShownSource(@OmitEmpty String type, @OmitEmpty String aggregation, @OmitEmpty String groupBy,
                               @OmitEmpty String label, @OmitEmpty boolean complement) {}

    private record Config(List<Item> sources) {}

    static List<Widget> shown(List<Widget> widgets) {
        return widgets.stream().map(EmbedWidgets::shown).toList();
    }

    private static Widget shown(Widget widget) {
        if (widget.config() == null) {
            return widget;
        }
        try {
            TreeMap<String, RawJson> config = GoJson.decode(widget.config().bytes(), new TypeReference<>() {});
            if (config == null || !config.containsKey("sources")) {
                return widget;
            }
            List<ShownSource> sources = GoJson.decode(config.get("sources").bytes(), new TypeReference<>() {});
            config.put("sources", RawJson.of(sources));
            return new Widget(widget.id(), widget.title(), widget.widgetType(), RawJson.of(config));
        } catch (IOException e) {
            throw new IllegalStateException("widget " + widget.id() + " of a shared dashboard: " + e.getMessage(), e);
        }
    }

    /**
     * What the dashboard page would ask for this widget, null when it has no sources. Keep it in step with
     * {@code widget-renderer.svelte}. The signed filters win over a source's own.
     */
    static MetricQueryRequest query(Widget widget, EmbedView view) throws IOException {
        List<Item> sources = RawJson.decode(widget.config(), Config.class).sources();
        if (sources == null || sources.isEmpty()) {
            return null;
        }
        List<Item> queries = new ArrayList<>(sources.stream().map(source -> filtered(source, view)).toList());
        Item first = queries.getFirst();
        boolean wholeRange = switch (widget.widgetType()) {
            case "rating_bar", "breakdown_table" -> true;
            case "single_value", "gauge" -> HistogramAggregation.isHistogramOnly(first.aggregation());
            default -> false;
        };
        if (widget.widgetType().equals("breakdown_table")) {
            boolean counts = first.aggregation().equals("count") || first.aggregation().equals("sum");
            queries = counts ? List.of(first) : List.of(first, first.withAggregation("count"));
        }
        return new MetricQueryRequest(queries, view.from(), view.to(), 0, wholeRange);
    }

    private static Item filtered(Item stored, EmbedView view) {
        Item source = stored == null ? Item.EMPTY : stored;
        Map<String, String> filters = new TreeMap<>();
        // The dashboard page sends a query source with the scope filters only; its matchers are its filters.
        if (!WidgetQueries.isQuerySource(source.type()) && source.tagFilters() != null) {
            filters.putAll(source.tagFilters());
        }
        if (view.tagFilters() != null) {
            filters.putAll(view.tagFilters());
        }
        return source.withTagFilters(filters);
    }
}
