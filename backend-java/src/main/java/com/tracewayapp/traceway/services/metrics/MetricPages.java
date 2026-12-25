package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.dto.metrics.ServerMetricsResponse;
import com.tracewayapp.traceway.dto.metrics.TrafficMetricsResponse;
import com.tracewayapp.traceway.repositories.telemetry.EndpointReads;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** The fixed sets of tiles for an application, its traffic and its servers, by default over the last day. */
@Service
public class MetricPages {
    private static final Duration DAY = Duration.ofDays(1);

    private final EndpointReads endpointReads;
    private final ExceptionReads exceptionReads;
    private final MetricReads metricReads;

    MetricPages(EndpointReads endpointReads, ExceptionReads exceptionReads, MetricReads metricReads) {
        this.endpointReads = endpointReads;
        this.exceptionReads = exceptionReads;
        this.metricReads = metricReads;
    }

    public ServerMetricsResponse application(UUID projectId, String from, String to) {
        OffsetDateTime now = now();
        Tiles tiles = tiles(projectId, from, to, now);
        return new ServerMetricsResponse(tiles.ofGoRuntime(), tiles.servers(), now);
    }

    public ServerMetricsResponse servers(UUID projectId, String from, String to) {
        OffsetDateTime now = now();
        Tiles tiles = tiles(projectId, from, to, now);
        return new ServerMetricsResponse(tiles.ofHosts(), tiles.servers(), now);
    }

    public TrafficMetricsResponse traffic(UUID projectId, String from, String to) {
        OffsetDateTime now = now();
        return new TrafficMetricsResponse(tiles(projectId, from, to, now).ofRequests(), now);
    }

    private Tiles tiles(UUID projectId, String from, String to, OffsetDateTime now) {
        return new Tiles(endpointReads, exceptionReads, metricReads,
                RequestedRange.of(projectId, from, to, now.toInstant(), DAY), List.of());
    }

    /** The page shows it with the UTC offset of the server. */
    public static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneId.systemDefault());
    }
}
