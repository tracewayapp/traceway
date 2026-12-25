package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.IssueGroup;
import com.tracewayapp.traceway.models.telemetry.TrendPoint;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The occurrences that share a hash.
 *
 * @param hourlyTrend the last day, only in a list
 */
public record IssueResponse(String exceptionHash, String stackTrace, Instant lastSeen, Instant firstSeen, long count,
        @OmitEmpty @Nullable List<TrendPoint> hourlyTrend) {
    public static IssueResponse of(IssueGroup issue) {
        return new IssueResponse(issue.exceptionHash(), issue.stackTrace(), issue.lastSeen(), issue.firstSeen(), issue.count(),
                issue.hourlyTrend());
    }
}
