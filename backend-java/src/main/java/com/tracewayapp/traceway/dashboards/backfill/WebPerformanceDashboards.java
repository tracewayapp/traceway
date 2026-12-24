package com.tracewayapp.traceway.dashboards.backfill;

import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.dashboards.Definitions;
import com.tracewayapp.traceway.json.RawJson;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jdbi.v3.core.Handle;

/**
 * Moves installed copies of the Web Performance template to percentiles. The first version charted averages because the
 * query API had nothing else; the same metric names are distributions now, so a p75 is what the web vitals are defined by. A
 * dashboard nobody edited becomes the current template; in an edited one only the untouched widgets are replaced.
 */
@Singleton
final class WebPerformanceDashboards {
    private static final String TEMPLATE = "browser-performance";
    /** Its title changed with its meaning. */
    private static final Map<String, String> RENAMED = Map.of("Poor LCP Page Views", "LCP Ratings");

    private final InstalledCopies installedCopies;

    @Inject
    WebPerformanceDashboards(InstalledCopies installedCopies) {
        this.installedCopies = installedCopies;
    }

    private record Original(String widgetType, RawJson config) {}

    /**
     * The template's widgets as first seeded, by title. An installed widget equal to one of these was never edited, so it can
     * take the percentile version; anything else is the user's and is left alone.
     */
    private static final Map<String, Original> ORIGINALS = Map.ofEntries(
            chart("Largest Contentful Paint (ms)", averageAnd("browser.web_vital.lcp", "Slowest")),
            chart("Interaction to Next Paint (ms)", averageAnd("browser.web_vital.inp", "Slowest")),
            chart("Cumulative Layout Shift", averageAnd("browser.web_vital.cls", "Worst")),
            chart("First Contentful Paint (ms)", average("browser.web_vital.fcp")),
            chart("Time to First Byte (ms)", average("browser.web_vital.ttfb")),
            bars("Poor LCP Page Views", """
                    {"aggregation":"count","label":"Poor","name":"browser.web_vital.lcp","tagFilters":{"rating":"poor"},"type":"metric"}"""),
            chart("LCP by Browser (ms)", grouped("avg", "browser.name", "browser.web_vital.lcp")),
            chart("Route Change Duration (ms)", averageAnd("browser.route_timing.duration", "Slowest")),
            chart("Route Change Duration by Page (ms)", grouped("avg", "url.path", "browser.route_timing.duration")),
            bars("Long Tasks", labelled("count", "Blocks of 50 ms or more", "browser.long_task.duration")),
            chart("Longest Main-Thread Block (ms)", labelled("max", "Longest", "browser.long_task.duration")),
            bars("Long Tasks by Page", grouped("count", "url.path", "browser.long_task.duration")),
            chart("Page Load (ms)", labelled("avg", "Load event", "browser.page_load.duration") + ","
                    + labelled("avg", "DOM content loaded", "browser.page_load.dom_content_loaded")));

    private static Map.Entry<String, Original> chart(String title, String sources) {
        return original(title, "line_chart", sources);
    }

    private static Map.Entry<String, Original> bars(String title, String sources) {
        return original(title, "bar_chart", sources);
    }

    private static Map.Entry<String, Original> original(String title, String widgetType, String sources) {
        return Map.entry(title, new Original(widgetType, new RawJson("{\"sources\":[" + sources + "]}")));
    }

    private static String labelled(String aggregation, String label, String metric) {
        return "{\"aggregation\":\"%s\",\"label\":\"%s\",\"name\":\"%s\",\"type\":\"metric\"}".formatted(aggregation, label, metric);
    }

    private static String grouped(String aggregation, String groupBy, String metric) {
        return "{\"aggregation\":\"%s\",\"groupBy\":\"%s\",\"name\":\"%s\",\"type\":\"metric\"}"
                .formatted(aggregation, groupBy, metric);
    }

    private static String average(String metric) {
        return labelled("avg", "Average", metric);
    }

    private static String averageAnd(String metric, String maximum) {
        return average(metric) + "," + labelled("max", maximum, metric);
    }

    int moveToPercentiles(Handle tx) throws IOException {
        return installedCopies.upgrade(tx, TEMPLATE, template -> installed -> upgrade(installed, template));
    }

    static List<Widget> upgrade(List<Widget> installed, List<Widget> template) {
        boolean unedited = installed.size() == ORIGINALS.size() && installed.stream().allMatch(WebPerformanceDashboards::isOriginal);
        return unedited ? current(installed, template) : installed.stream().map(w -> replaced(w, template)).toList();
    }

    /** The template as it is now, new widgets included; a widget that has a successor hands its id on. */
    private static List<Widget> current(List<Widget> installed, List<Widget> template) {
        Map<String, String> ids = new HashMap<>();
        installed.forEach(w -> ids.put(currentTitle(w), w.id()));
        List<Widget> out = new ArrayList<>(template.size());
        for (Widget w : template) {
            String id = ids.get(w.title());
            out.add(w.withId(id == null || id.isEmpty() ? Definitions.newWidgetId(Set.copyOf(ids.values())) : id));
        }
        return out;
    }

    private static Widget replaced(Widget widget, List<Widget> template) {
        if (!isOriginal(widget)) {
            return widget;
        }
        String title = currentTitle(widget);
        return template.stream().filter(w -> w.title().equals(title)).reduce((first, last) -> last)
                .map(w -> w.withId(widget.id())).orElse(widget);
    }

    /** The titles carried their unit before widgets had one. */
    private static String currentTitle(Widget widget) {
        String title = widget.title();
        return RENAMED.getOrDefault(title, title.endsWith(" (ms)") ? title.substring(0, title.length() - 5) : title);
    }

    static boolean isOriginal(Widget widget) {
        Original original = ORIGINALS.get(widget.title());
        return original != null && original.widgetType.equals(widget.widgetType()) && widget.config() != null
                && RawJson.sameValue(widget.config(), original.config);
    }
}
