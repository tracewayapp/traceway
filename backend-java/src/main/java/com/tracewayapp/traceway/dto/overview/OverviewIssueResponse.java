package com.tracewayapp.traceway.dto.overview;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.IssueGroup;
import com.tracewayapp.traceway.models.telemetry.TrendPoint;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** An issue and the project it belongs to. */
public record OverviewIssueResponse(String exceptionHash, String stackTrace, Instant lastSeen, Instant firstSeen, long count,
        @OmitEmpty List<TrendPoint> hourlyTrend, UUID projectId, String projectName) {

    public static OverviewIssueResponse of(IssueGroup issue, UUID projectId, String projectName) {
        return new OverviewIssueResponse(issue.exceptionHash(), issue.stackTrace(), issue.lastSeen(), issue.firstSeen(),
                issue.count(), List.of(), projectId, projectName);
    }

    public OverviewIssueResponse withTrend(List<TrendPoint> trend) {
        return new OverviewIssueResponse(exceptionHash, stackTrace, lastSeen, firstSeen, count, trend, projectId, projectName);
    }
}
