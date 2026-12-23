package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.Endpoint;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The reads over endpoints_v2 and slow_endpoints. */
public interface EndpointReads {
    static EndpointReads get() {
        return Repositories.get(EndpointReads.class);
    }

    /** One endpoint over a range. A streaming one keeps its latency at 0: how long a connection lived is not latency. */
    record Stats(String endpoint, long count, long p50Duration, long p95Duration, long p99Duration, long avgDuration,
                 Instant lastSeen, double impact, String impactReason, boolean isStream, boolean hasRoot, boolean hasNonRoot) {}

    /** Durations in milliseconds, the error rate in percent, throughput per minute. */
    record DetailStats(long count, double avgDuration, double medianDuration, double p95Duration, double p99Duration,
                       double apdex, double errorRate, double throughput, boolean isStream) {}

    record ChartPoint(Instant timestamp, String endpoint, double value) {}

    /** The five largest endpoints and "Other" for the rest. */
    record StackedChart(List<String> endpoints, List<ChartPoint> series) {}

    record SlowThreshold(long offsetMs, String reason) {}

    long count(Window window);

    boolean exists(Window window);

    Page<Endpoint> list(Window window, Page.Request page, String orderBy);

    Page<Stats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order);

    /** The endpoints with the largest impact, null without any. */
    List<Stats> worst(Window window, int limit);

    Page<Endpoint> ofEndpoint(Window window, String endpoint, String search, List<AttributeFilter> filters, Page.Request page,
                              SortOrder order);

    DetailStats stats(Window window, String endpoint);

    /** {@code metric} is total_time, p50, p95 or p99. */
    StackedChart stackedChart(Window window, int intervalMinutes, String metric, NameFilter filter);

    /** Looks within a day of {@code recordedAt}, or everywhere when it is null. */
    Optional<Endpoint> find(UUID projectId, UUID id, Instant recordedAt);

    /** The requests that belong to a trace, in any of the projects, oldest first. */
    List<Endpoint> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt);

    List<TimePoint> countOverTime(Window window, int intervalMinutes);

    /** In milliseconds. */
    List<TimePoint> averageDurationOverTime(Window window, int intervalMinutes);

    /** In percent. */
    List<TimePoint> errorRateOverTime(Window window, int intervalMinutes);

    Optional<SlowThreshold> slowThreshold(UUID projectId, String endpoint);

    void setSlowThreshold(UUID projectId, String endpoint, long offsetMs, String reason);
}
