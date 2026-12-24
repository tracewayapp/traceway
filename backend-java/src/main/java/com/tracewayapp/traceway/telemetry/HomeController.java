package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.metrics.MetricsController;
import com.tracewayapp.traceway.metrics.Tile;
import com.tracewayapp.traceway.metrics.Tiles;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.Window;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

/** {@code dashboard.controller.go} and {@code metric_record.controller.go}: the home page of a project. */
final class HomeController {
    private HomeController() {}

    private static final Duration DAY = Duration.ofHours(24);
    private static final int LISTED = 10;

    record Overview(List<ExceptionReads.Group> recentIssues, List<EndpointReads.Stats> worstEndpoints, boolean hasData) {}

    record Metrics(List<Tile> metrics, List<String> availableServers, OffsetDateTime lastUpdated) {}

    record Comparison(double current, double previous, double percentChange) {
        static Comparison of(double current, double previous) {
            return new Comparison(current, previous, previous == 0 ? 0 : (current - previous) / previous * 100);
        }
    }

    record Stats(Comparison requests, Comparison exceptions, Comparison memoryUsage, Comparison cpuUsage) {}

    static void overview(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        Monitoring.setAttribute("project_id", projectId);
        Instant now = Instant.now();
        Window day = new Window(projectId, now.minus(DAY), now);
        List<ExceptionReads.Group> issues = Failed.within("loading recent issues", "error loading recent issues",
                () -> ExceptionReads.get().grouped(day, new ExceptionReads.Search("", "issues", false), new Page.Request(1, LISTED),
                        "last_seen").rows());
        List<EndpointReads.Stats> worst = Failed.within("loading worst endpoints", "error loading worst endpoints",
                () -> EndpointReads.get().worst(day, LISTED));
        boolean quiet = (worst == null || worst.isEmpty()) && (issues == null || issues.isEmpty());
        c.json(200, new Overview(issues, worst, !quiet || Failed.within("checking project data", "error checking project data",
                () -> SetupGuide.hasData(projectId, now))));
    }

    static void metrics(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        OffsetDateTime at = MetricsController.now();
        Instant now = at.toInstant();
        Instant from = orElse(Requests.time(c.query("fromDate")), now.minus(DAY));
        Instant to = orElse(Requests.time(c.query("toDate")), now);
        String servers = c.query("servers");
        Tiles tiles = new Tiles(new Window(projectId, from, to),
                servers.isEmpty() ? List.of() : List.of(servers.split(",", -1)));
        List<Tile> metrics = Stream.of(tiles.ofRequests(), tiles.ofHosts(), tiles.ofGoRuntime()).flatMap(List::stream).toList();
        c.json(200, new Metrics(metrics, tiles.servers(), at));
    }

    private static Instant orElse(Instant time, Instant fallback) {
        return time == null ? fallback : time;
    }

    /** The last 24 hours against the 24 before. */
    static void stats(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        Instant now = Instant.now();
        Window today = new Window(projectId, now.minus(DAY), now);
        Window yesterday = new Window(projectId, now.minus(DAY.multipliedBy(2)), now.minus(DAY));
        BiFunction<String, Function<Window, Number>, Comparison> compare = (what, read) -> Failed.within("loading " + what,
                "error loading " + what, () -> Comparison.of(read.apply(today).doubleValue(), read.apply(yesterday).doubleValue()));
        c.json(200, new Stats(compare.apply("requests stats", EndpointReads.get()::count),
                compare.apply("exceptions stats", ExceptionReads.get()::count),
                compare.apply("ram usage", window -> MetricReads.get().average(window, MetricReads.MEMORY_USAGE)),
                compare.apply("cpu usage", window -> MetricReads.get().average(window, MetricReads.CPU_USAGE))));
    }
}
