package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.Window;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

/** {@code dashboard.controller.go} and {@code metric_record.controller.go}: the home page of a project. */
final class HomeController {
    private HomeController() {}

    private static final Duration DAY = Duration.ofHours(24);
    private static final int LISTED = 10;

    record Overview(List<ExceptionReads.Group> recentIssues, List<EndpointReads.Stats> worstEndpoints, boolean hasData) {}

    record Metrics(List<HomeMetric> metrics, List<String> availableServers, Instant lastUpdated) {}

    record Comparison(double current, double previous, double percentChange) {
        static Comparison of(double current, double previous) {
            return new Comparison(current, previous, previous == 0 ? 0 : (current - previous) / previous * 100);
        }
    }

    record Stats(Comparison requests, Comparison exceptions, Comparison memoryUsage, Comparison cpuUsage) {}

    static void overview(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        Instant now = Instant.now();
        Window day = new Window(projectId, now.minus(DAY), now);
        List<ExceptionReads.Group> issues = ExceptionReads.get()
                .grouped(day, new ExceptionReads.Search("", "issues", false), new Page.Request(1, LISTED), "last_seen").rows();
        List<EndpointReads.Stats> worst = EndpointReads.get().worst(day, LISTED);
        boolean quiet = (worst == null || worst.isEmpty()) && (issues == null || issues.isEmpty());
        c.json(200, new Overview(issues, worst, !quiet || SetupGuide.hasData(projectId, now)));
    }

    static void metrics(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        Instant now = Instant.now();
        Instant from = orElse(Requests.time(c.query("fromDate")), now.minus(DAY));
        Instant to = orElse(Requests.time(c.query("toDate")), now);
        String servers = c.query("servers");
        HomeMetrics metrics = new HomeMetrics(new Window(projectId, from, to),
                servers.isEmpty() ? List.of() : List.of(servers.split(",", -1)));
        c.json(200, new Metrics(Stream.concat(metrics.ofRequests(), metrics.ofServers()).toList(), metrics.servers(), now));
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
        Function<Function<Window, Number>, Comparison> compare =
                read -> Comparison.of(read.apply(today).doubleValue(), read.apply(yesterday).doubleValue());
        c.json(200, new Stats(compare.apply(EndpointReads.get()::count), compare.apply(ExceptionReads.get()::count),
                compare.apply(window -> MetricReads.get().average(window, MetricReads.MEMORY_USAGE)),
                compare.apply(window -> MetricReads.get().average(window, MetricReads.CPU_USAGE))));
    }
}
