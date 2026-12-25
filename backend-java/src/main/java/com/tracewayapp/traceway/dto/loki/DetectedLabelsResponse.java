package com.tracewayapp.traceway.dto.loki;

import java.util.List;

/** The labels Grafana's Logs Drilldown offers, of which there are none. */
public record DetectedLabelsResponse(List<String> detectedLabels) {
    public static final DetectedLabelsResponse NONE = new DetectedLabelsResponse(List.of());
}
