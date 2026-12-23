package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.monitors.model.CheckResult;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The run history, {@code check_results} in the telemetry store. */
public interface CheckResultRepository {
    static CheckResultRepository get() {
        return Repositories.get(CheckResultRepository.class);
    }

    /** One page of a check's results. */
    record Page(List<CheckResult.Entry> entries, long total) {}

    void insert(CheckResult result, Duration limit);

    /** Newest first; {@code status} is empty for every outcome. */
    Page findByCheck(UUID projectId, int checkId, Instant from, Instant to, String status, int page, int pageSize);

    /** Per check id; a check without results is absent. */
    Map<Integer, CheckResult.Aggregates> aggregatesByProject(UUID projectId, Instant from, Instant to);

    /** Buckets start at multiples of the interval since the epoch, like the other backends. */
    List<CheckResult.SeriesPoint> seriesByCheck(UUID projectId, int checkId, Instant from, Instant to, int intervalMinutes);
}
