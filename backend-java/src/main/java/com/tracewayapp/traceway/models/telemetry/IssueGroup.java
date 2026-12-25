package com.tracewayapp.traceway.models.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.time.Instant;
import java.util.List;

/** The occurrences that share a hash: an issue. */
public record IssueGroup(String exceptionHash, String stackTrace, Instant lastSeen, Instant firstSeen, long count,
             @OmitEmpty List<TrendPoint> hourlyTrend) {
    public IssueGroup withTrend(List<TrendPoint> trend) {
        return new IssueGroup(exceptionHash, stackTrace, lastSeen, firstSeen, count, trend);
    }
}
