package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.dto.metrics.MetricQueryItem;
import com.tracewayapp.traceway.dto.metrics.MetricQueryRequest;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramAggregation;
import com.tracewayapp.traceway.services.metrics.widget.WidgetQueries;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/** What a viewer of a shared dashboard sees of its widgets, and the queries the server runs for them. */
final class EmbedWidgets {
    private EmbedWidgets() {}

    /**
     * The fields of a source the page draws with. What a source queries (its metric, saved filters and threshold) stays on
     * the server: a saved filter can name an account other than the viewer's.
     */
    private record ShownSource(@OmitEmpty String type, @OmitEmpty String aggregation, @OmitEmpty String groupBy,
                               @OmitEmpty String label, @OmitEmpty boolean complement) {}

    private record Config(List<MetricQueryItem> sources) {}

    static List<Widget> shown(List<Widget> widgets) {
        return widgets.stream().map(EmbedWidgets::shown).toList();
    }

    private static Widget shown(Widget widget) {
        if (widget.config() == null) {
            return widget;
        }
        try {
            TreeMap<String, RawJson> config = Json.decode(widget.config().bytes(), new TypeReference<>() {});
            if (config == null || !config.containsKey("sources")) {
                return widget;
            }
            List<ShownSource> sources = Json.decode(config.get("sources").bytes(), new TypeReference<>() {});
            config.put("sources", RawJson.of(sources));
            return new Widget(widget.id(), widget.title(), widget.widgetType(), RawJson.of(config));
        } catch (JacksonException e) {
            throw new IllegalStateException("widget " + widget.id() + " of a shared dashboard: " + e.getMessage(), e);
        }
    }

    /**
     * What the dashboard page would ask for this widget, empty when it has no sources. Keep it in step with
     * {@code widget-renderer.svelte}. The signed filters win over a source's own.
     */
    static Optional<MetricQueryRequest> query(Widget widget, EmbedView view) {
        List<MetricQueryItem> sources = RawJson.decode(widget.config(), Config.class).sources();
        if (sources == null || sources.isEmpty()) {
            return Optional.empty();
        }
        List<MetricQueryItem> queries = new ArrayList<>(sources.stream().map(source -> filtered(source, view)).toList());
        MetricQueryItem first = queries.getFirst();
        boolean wholeRange = switch (widget.widgetType()) {
            case "rating_bar", "breakdown_table" -> true;
            case "single_value", "gauge" -> HistogramAggregation.isHistogramOnly(first.aggregation());
            default -> false;
        };
        if (widget.widgetType().equals("breakdown_table")) {
            boolean counts = first.aggregation().equals("count") || first.aggregation().equals("sum");
            queries = counts ? List.of(first) : List.of(first, first.withAggregation("count"));
        }
        return Optional.of(new MetricQueryRequest(queries, view.from(), view.to(), 0, wholeRange));
    }

    private static MetricQueryItem filtered(@Nullable MetricQueryItem stored, EmbedView view) {
        MetricQueryItem source = stored == null ? MetricQueryItem.EMPTY : stored;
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
