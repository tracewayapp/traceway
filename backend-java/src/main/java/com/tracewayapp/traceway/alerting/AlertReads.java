package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.EventAlerts.ReportedException;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.ExceptionOwner;
import com.tracewayapp.traceway.telemetry.Impact;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The telemetry reads behind the alert rules, one implementation per telemetry store. Windows include both ends. */
interface AlertReads {
    static AlertReads get() {
        return Repositories.get(AlertReads.class);
    }

    record Window(UUID projectId, Instant from, Instant to) {}

    record Requests(long total, long errors) {}

    record ApdexCounts(long total, long satisfied, long tolerating) {}

    /** The endpoint, task or AI trace an exception happened in; both names empty when it stands alone. */
    record Owner(String traceType, String name) {
        static final Owner NONE = new Owner("", "");
    }

    /** Requests and those that answered 500 or more. A null endpoint is all of them. */
    Requests requests(Window w, String endpoint);

    ApdexCounts apdex(Window w);

    /** Latency percentile in milliseconds, NaN or 0 without requests. A null endpoint is all of them. */
    double endpointLatencyMs(Window w, String endpoint, double quantile);

    double taskDurationMs(Window w, String task, double quantile);

    /** Exceptions without messages. */
    long exceptions(Window w);

    long tasks(Window w, String task);

    /** Tasks with an exception recorded on their own span; one caught further down did not fail them. */
    long failedTasks(Window w, String task);

    /** When the project last sent the kind of data, or null. {@code endpoints}, {@code exceptions}, {@code metrics} or {@code tasks}. */
    Instant lastSeen(UUID projectId, String dataType);

    /** The last 24 hours of every endpoint with at least {@code minRequests} requests. */
    List<Impact.Input> impact(UUID projectId, long minRequests, Instant now);

    /** One value per series, in group key order, at most {@link MetricSeries#MAX_SCANNED}. */
    List<MetricSeries.Series> metric(Window w, MetricSeries.Config cfg);

    long occurrences(UUID projectId, String hash);

    boolean isArchived(UUID projectId, String hash);

    long occurrencesSinceArchive(UUID projectId, String hash);

    Optional<ReportedException> latestException(UUID projectId, String hash);

    default Owner owner(ReportedException exception) {
        if (exception.traceId() == null || exception.spanId() == null) {
            return Owner.NONE;
        }
        ExceptionOwner owner = ExceptionOwner.find(exception.projectId(), exception.traceId(), exception.spanId(), exception.recordedAt());
        return owner == null ? Owner.NONE : new Owner(owner.traceType(), owner.name());
    }

    /** The summed cost of each conversation since a time. */
    Map<String, Double> conversationCosts(UUID projectId, List<String> conversationIds, Instant since);
}
