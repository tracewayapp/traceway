package com.tracewayapp.traceway.dashboards.grafana;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.json.RawJson;
import java.util.List;

/**
 * The parts of a Grafana export the importer reads. A dashboard comes on its own, inside the {@code dashboard} of an API
 * answer, or as the {@code spec} of a resource file.
 */
record GrafanaDocument(@JsonProperty("__inputs") List<Input> inputs, Templating templating, GrafanaDocument dashboard,
                       String kind, GrafanaDocument spec, String title, String description, List<Panel> panels) {

    record Input(String name, String type, String pluginId) {}

    record Templating(List<Variable> list) {}

    record Variable(String name, String type, RawJson query, Current current) {}

    record Current(RawJson value) {}

    record Panel(String type, String title, String description, GridPos gridPos, RawJson fieldConfig, RawJson datasource,
                 List<Target> targets, List<Panel> panels) {}

    record GridPos(int h, int w) {}

    /** Other plugins put objects or numbers where Tempo has text, so those fields stay raw. */
    record Target(String expr, RawJson query, RawJson queryType, RawJson metricsQueryType, RawJson step, boolean hide,
                  String legendFormat, RawJson datasource) {}

    GrafanaDocument root() {
        if (dashboard != null) {
            return dashboard;
        }
        return "Dashboard".equals(kind) && spec != null ? spec : this;
    }
}
