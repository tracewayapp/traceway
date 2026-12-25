package com.tracewayapp.traceway.dto.loki;

import java.util.List;

/** The patterns Grafana's Logs Drilldown shows, of which there are none. */
public record PatternsResponse(List<String> data, String status) {
    public static final PatternsResponse NONE = new PatternsResponse(List.of(), "success");
}
