package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.Task;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The reads over tasks_v2. */
public interface TaskReads {
    static TaskReads get() {
        return Repositories.get(TaskReads.class);
    }

    record Stats(String taskName, long count, long p50Duration, long p95Duration, long avgDuration, Instant lastSeen,
                 boolean hasRoot, boolean hasNonRoot) {}

    /** Durations in milliseconds, throughput per minute. */
    record DetailStats(long count, double avgDuration, double medianDuration, double p95Duration, double p99Duration,
                       double throughput) {}

    Page<Task> list(Window window, Page.Request page, String orderBy);

    Page<Stats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order);

    Page<Task> ofTask(Window window, String task, Page.Request page, SortOrder order);

    DetailStats stats(Window window, String task);

    /** Looks within a day of {@code recordedAt}, or everywhere when it is null. */
    Optional<Task> find(UUID projectId, UUID id, Instant recordedAt);

    /** The runs that belong to a trace, in any of the projects, oldest first. */
    List<Task> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt);
}
