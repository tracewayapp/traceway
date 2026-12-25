package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.metrics.ServerMetricsResponse;
import com.tracewayapp.traceway.dto.metrics.Tile;
import com.tracewayapp.traceway.dto.telemetry.HomeOverviewResponse;
import com.tracewayapp.traceway.dto.telemetry.HomeStatsResponse;
import com.tracewayapp.traceway.dto.telemetry.HomeStatsResponse.Comparison;
import com.tracewayapp.traceway.dto.telemetry.IssueResponse;
import com.tracewayapp.traceway.models.telemetry.EndpointStats;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.search.IssueSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.EndpointReads;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import com.tracewayapp.traceway.services.metrics.Tiles;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.ToDoubleFunction;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** The home page of a project. */
@Service
public class HomeService {
    private static final Duration DAY = Duration.ofHours(24);
    private static final int LISTED = 10;

    private final ExceptionReads exceptionReads;
    private final EndpointReads endpointReads;
    private final MetricReads metricReads;
    private final SetupGuide setupGuide;

    HomeService(ExceptionReads exceptionReads, EndpointReads endpointReads, MetricReads metricReads, SetupGuide setupGuide) {
        this.exceptionReads = exceptionReads;
        this.endpointReads = endpointReads;
        this.metricReads = metricReads;
        this.setupGuide = setupGuide;
    }

    public HomeOverviewResponse overview(UUID projectId) {
        Monitoring.setAttribute("project_id", projectId);
        Instant now = Instant.now();
        Window day = new Window(projectId, now.minus(DAY), now);
        List<IssueResponse> issues;
        try (var _ = Monitoring.startSpan("loading recent issues")) {
            issues = exceptionReads.grouped(day, new IssueSearch("", "issues", false), new Page.Request(1, LISTED),
                    "last_seen").map(IssueResponse::of).rows();
        }
        List<EndpointStats> worst;
        try (var _ = Monitoring.startSpan("loading worst endpoints")) {
            worst = endpointReads.worst(day, LISTED);
        }
        boolean quiet = isEmpty(issues) && isEmpty(worst);
        return new HomeOverviewResponse(issues, worst, !quiet || hasData(projectId, now));
    }

    private static boolean isEmpty(@Nullable List<?> rows) {
        return rows == null || rows.isEmpty();
    }

    private boolean hasData(UUID projectId, Instant now) {
        try (var _ = Monitoring.startSpan("checking project data")) {
            return setupGuide.hasData(projectId, now);
        }
    }

    /**
     * @param from 24 hours ago when it is null
     * @param to now when it is null
     * @param servers the only servers to show, all of them when empty
     */
    public ServerMetricsResponse metrics(UUID projectId, @Nullable Instant from, @Nullable Instant to, List<String> servers) {
        // Answered with the offset of the server, which the dashboard shows it in.
        OffsetDateTime now = OffsetDateTime.now();
        Window range = new Window(projectId, from == null ? now.toInstant().minus(DAY) : from, to == null ? now.toInstant() : to);
        Tiles tiles = new Tiles(endpointReads, exceptionReads, metricReads, range, servers);
        List<Tile> metrics = Stream.of(tiles.ofRequests(), tiles.ofHosts(), tiles.ofGoRuntime()).flatMap(List::stream).toList();
        return new ServerMetricsResponse(metrics, tiles.servers(), now);
    }

    public HomeStatsResponse stats(UUID projectId) {
        Instant now = Instant.now();
        Window today = new Window(projectId, now.minus(DAY), now);
        Window yesterday = new Window(projectId, now.minus(DAY.multipliedBy(2)), now.minus(DAY));
        return new HomeStatsResponse(
                compare("loading requests stats", today, yesterday, endpointReads::count),
                compare("loading exceptions stats", today, yesterday, exceptionReads::count),
                compare("loading ram usage", today, yesterday, window -> metricReads.average(window, MetricReads.MEMORY_USAGE)),
                compare("loading cpu usage", today, yesterday, window -> metricReads.average(window, MetricReads.CPU_USAGE)));
    }

    private static Comparison compare(String span, Window today, Window yesterday, ToDoubleFunction<Window> read) {
        try (var _ = Monitoring.startSpan(span)) {
            return Comparison.of(read.applyAsDouble(today), read.applyAsDouble(yesterday));
        }
    }
}
