package com.tracewayapp.traceway.dto.dashboards;

import java.util.List;

/** Why nothing of a Grafana dashboard was imported. */
public record GrafanaImportRefusal(String error, List<String> warnings) {}
