package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/** The fixed sets of tiles for an application, its traffic and its servers. */
@Singleton
public final class MetricsController {
    private final EndpointReads endpointReads;
    private final ExceptionReads exceptionReads;
    private final MetricReads metricReads;

    @Inject
    MetricsController(EndpointReads endpointReads, ExceptionReads exceptionReads, MetricReads metricReads) {
        this.endpointReads = endpointReads;
        this.exceptionReads = exceptionReads;
        this.metricReads = metricReads;
    }

    record ServerMetrics(List<Tile> metrics, List<String> availableServers, OffsetDateTime lastUpdated) {}

    record StatsMetrics(List<Tile> metrics, OffsetDateTime lastUpdated) {}

    private Tiles tiles(Ctx c, OffsetDateTime at) {
        UUID projectId = Uuids.parse(c.query("projectId"));
        if (projectId == null) {
            throw HttpException.badRequest("Invalid project ID");
        }
        Instant now = at.toInstant();
        return new Tiles(endpointReads, exceptionReads, metricReads, new Window(projectId, MetricDiscoveryController
                .time(c.query("fromDate"), now.minus(Duration.ofHours(24))),
                MetricDiscoveryController.time(c.query("toDate"), now)), List.of());
    }

    /** With the server's own UTC offset, as Go writes a time it has just read from the clock. */
    public static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneId.systemDefault());
    }

    public void application(Ctx c) {
        OffsetDateTime now = now();
        Tiles tiles = tiles(c, now);
        List<String> servers = tiles.servers();
        c.json(200, new ServerMetrics(tiles.ofGoRuntime(), servers, now));
    }

    public void server(Ctx c) {
        OffsetDateTime now = now();
        Tiles tiles = tiles(c, now);
        List<String> servers = tiles.servers();
        c.json(200, new ServerMetrics(tiles.ofHosts(), servers, now));
    }

    public void stats(Ctx c) {
        OffsetDateTime now = now();
        c.json(200, new StatsMetrics(tiles(c, now).ofRequests(), now));
    }
}
