package com.tracewayapp.traceway.dashboards.backfill;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.json.RawJson;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.jdbi.v3.core.Handle;

/** The widgets installed from the OTel agent template before it learned rates, filters and groups. */
@Singleton
final class OtelAgentDashboards {
    private static final String TEMPLATE = "traceway-otel-agent";
    private static final String FILESYSTEM_METRIC = "system.filesystem.utilization";
    private static final Set<String> ORIGINAL_FIELDS = Set.of("type", "name", "aggregation");
    /**
     * The template once filtered filesystem utilization on state=used, an attribute the hostmetrics receiver only puts on
     * system.filesystem.usage, so that widget charted nothing for any real collector.
     */
    private static final RawJson BROKEN_FILESYSTEM_SOURCES = new RawJson("""
            [{"type":"metric","name":"system.filesystem.utilization","aggregation":"max","tagFilters":{"state":"used"},\
            "groupBy":"server_name","label":"Used"}]""");

    private final InstalledCopies installedCopies;

    @Inject
    OtelAgentDashboards(InstalledCopies installedCopies) {
        this.installedCopies = installedCopies;
    }

    /** Gives every widget nobody edited the sources its metric has in the template. */
    int upgradeSources(Handle tx) throws IOException {
        return installedCopies.upgrade(tx, TEMPLATE, template -> {
            Map<String, RawJson> current = sourcesByMetric(template);
            return installed -> replace(installed, sources -> current.get(originalMetric(sources)));
        });
    }

    int fixFilesystemSource(Handle tx) throws IOException {
        return installedCopies.upgrade(tx, TEMPLATE, template -> {
            RawJson fixed = sourcesByMetric(template).get(FILESYSTEM_METRIC);
            return installed -> replace(installed,
                    sources -> RawJson.sameValue(sources, BROKEN_FILESYSTEM_SOURCES) ? fixed : null);
        });
    }

    /** @param replacement the new sources of a widget, null to leave it as it is */
    private static List<Widget> replace(List<Widget> widgets, Function<RawJson, RawJson> replacement) throws IOException {
        List<Widget> out = new ArrayList<>(widgets.size());
        for (Widget w : widgets) {
            RawJson sources = InstalledCopies.sources(w);
            RawJson replaced = sources == null ? null : replacement.apply(sources);
            out.add(replaced == null ? w : InstalledCopies.withSources(w, replaced));
        }
        return out;
    }

    private static Map<String, RawJson> sourcesByMetric(List<Widget> template) throws IOException {
        Map<String, RawJson> byMetric = new HashMap<>();
        for (Widget w : template) {
            RawJson sources = InstalledCopies.sources(w);
            JsonNode name = sources == null ? null : RawJson.treeOrNull(sources).path(0).path("name");
            if (name != null && name.isTextual() && !name.textValue().isEmpty()) {
                byMetric.put(name.textValue(), sources);
            }
        }
        return byMetric;
    }

    /** The metric of sources that are still what the first template had: one metric, averaged, and nothing else set. */
    static String originalMetric(RawJson sources) {
        JsonNode list = RawJson.treeOrNull(sources);
        JsonNode source = list == null || list.size() != 1 ? null : list.get(0);
        if (source == null || !source.isObject() || !source.path("name").isTextual()
                || !source.properties().stream().allMatch(field -> ORIGINAL_FIELDS.contains(field.getKey()))) {
            return null;
        }
        JsonNode aggregation = source.path("aggregation");
        boolean averaged = aggregation.isMissingNode() || aggregation.isNull() || Set.of("", "avg").contains(aggregation.asText());
        return averaged && !aggregation.isNumber() ? source.path("name").textValue() : null;
    }
}
