package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.EndpointChart;
import com.tracewayapp.traceway.models.telemetry.EndpointStats;
import com.tracewayapp.traceway.models.telemetry.EndpointSummary;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.SlowThreshold;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The reads over endpoints_v2 and slow_endpoints. */
public interface EndpointReads {

    long count(Window window);

    boolean exists(Window window);

    Page<Endpoint> list(Window window, Page.Request page, String orderBy);

    Page<EndpointStats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order);

    /** The endpoints with the largest impact, null without any. */
    List<EndpointStats> worst(Window window, int limit);

    Page<Endpoint> ofEndpoint(Window window, String endpoint, String search, List<AttributeFilter> filters, Page.Request page,
                              SortOrder order);

    /** @throws UnknownSuggestionException when requests have no such field */
    List<String> suggest(Window window, String endpoint, String search, List<AttributeFilter> filters, FilterSuggestion wanted);

    EndpointSummary stats(Window window, String endpoint);

    /** {@code metric} is total_time, p50, p95 or p99. */
    EndpointChart stackedChart(Window window, int intervalMinutes, String metric, NameFilter filter);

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
