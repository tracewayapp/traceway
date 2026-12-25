package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.net.Url;
import com.tracewayapp.traceway.services.clientmetrics.MetricCatalog;
import com.tracewayapp.traceway.services.clientmetrics.Observation;
import com.tracewayapp.traceway.util.FloatText;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Turns the performance events of a browser SDK into observations of the client metrics catalog, so dashboards and alerts
 * read page performance from the same histograms whichever way the numbers arrive. The log record is stored as well: it keeps
 * the detail (the blocking script, the previous route) an aggregate cannot.
 */
final class BrowserEvents {
    private static final String WEB_VITAL = "browser.web_vital";

    /** A catalog metric and the attributes its value and dimensions are read from; dimensions map tag to attribute. */
    private record Measure(String metric, String valueAttribute, Map<String, String> dimensions) {}

    private static final Map<String, List<Measure>> MEASURES = Map.of(
            "browser.long_task", List.of(new Measure("browser.long_task.duration", "browser.long_task.duration",
                    Map.of("type", "browser.long_task.type"))),
            "browser.route_timing", List.of(new Measure("browser.route_timing.duration", "browser.route_timing.duration",
                    Map.of("outcome", "browser.route_timing.outcome", "type", "browser.route_timing.type"))),
            "browser.navigation_timing", List.of(
                    new Measure("browser.page_load.duration", "browser.navigation_timing.load_event_end", Map.of()),
                    new Measure("browser.page_load.dom_content_loaded",
                            "browser.navigation_timing.dom_content_loaded_event_end", Map.of())));

    private BrowserEvents() {}

    static List<Observation> observations(String event, LogRecord record) {
        Map<String, String> attributes = record.logAttributes();
        List<Observation> observations = new ArrayList<>();
        for (Measure measure : measures(event, attributes)) {
            Double value = FloatText.tryParse(attributes.getOrDefault(measure.valueAttribute(), ""));
            if (value == null || !Double.isFinite(value) || value < 0) {
                continue;
            }
            Map<String, String> dimensions = new HashMap<>();
            measure.dimensions().forEach((tag, attribute) -> putUnlessEmpty(dimensions, tag, attributes.get(attribute)));
            putUnlessEmpty(dimensions, "url.path", path(attributes.getOrDefault("url.full", "")));
            Map<String, String> resource = record.resourceAttributes() == null ? Map.of() : record.resourceAttributes();
            observations.add(new Observation(measure.metric(), value, record.timestamp(), resource, dimensions));
        }
        return observations;
    }

    private static List<Measure> measures(String event, Map<String, String> attributes) {
        if (!event.equals(WEB_VITAL)) {
            return MEASURES.getOrDefault(event, List.of());
        }
        String metric = WEB_VITAL + "." + attributes.getOrDefault("browser.web_vital.name", "").toLowerCase(Locale.ROOT);
        return MetricCatalog.find(metric) == null ? List.of() : List.of(new Measure(metric, "browser.web_vital.value",
                Map.of("rating", "browser.web_vital.rating", "navigation_type", "browser.web_vital.navigation_type")));
    }

    private static void putUnlessEmpty(Map<String, String> target, String key, String value) {
        if (value != null && !value.isEmpty()) {
            target.put(key, value);
        }
    }

    /**
     * The path of a page URL: the query and fragment would make every visit its own series. It stays percent-encoded, as the
     * SDKs that aggregate on the device send it, so both name the same series.
     */
    private static String path(String url) {
        if (url.isEmpty()) {
            return "";
        }
        try {
            return Url.parse(url).escapedPath();
        } catch (Url.ParseException e) {
            return "";
        }
    }
}
