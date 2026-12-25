package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.ArchiveRequest;
import com.tracewayapp.traceway.dto.telemetry.ArchiveResponse;
import com.tracewayapp.traceway.dto.telemetry.ExceptionDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.ExceptionResponse;
import com.tracewayapp.traceway.dto.telemetry.IssueDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.IssueListRequest;
import com.tracewayapp.traceway.dto.telemetry.IssueResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.dto.telemetry.UnarchiveRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.IssueGroup;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.TrendPoint;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.services.oncall.Pager;
import com.tracewayapp.traceway.services.recordings.RecordingReader;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** The errors and messages of a project, as issues and one by one. */
@Service
public class IssueService {
    private static final int MAX_HASHES = 100;
    private static final Duration TREND = Duration.ofHours(24);

    private final ExceptionReads exceptionReads;
    private final ExceptionOwners exceptionOwners;
    private final RecordingReader recordingReader;
    private final Pager pager;
    private final Db db;

    IssueService(ExceptionReads exceptionReads, ExceptionOwners exceptionOwners, RecordingReader recordingReader, Pager pager,
            Db db) {
        this.exceptionReads = exceptionReads;
        this.exceptionOwners = exceptionOwners;
        this.recordingReader = recordingReader;
        this.pager = pager;
        this.db = db;
    }

    public Page<IssueGroup> list(UUID projectId, IssueListRequest request) {
        ListRequest list = request.list();
        Page<IssueGroup> issues;
        try (var _ = Monitoring.startSpan("loading grouped exceptions")) {
            issues = exceptionReads.grouped(list.window(projectId), request.filter(), list.page(), list.orderBy());
        }
        if (issues.rows() == null || issues.rows().isEmpty()) {
            return issues;
        }
        Map<String, List<TrendPoint>> trends = trends(projectId, issues.rows());
        return issues.map(issue -> issue.withTrend(trends.getOrDefault(issue.exceptionHash(), List.of())));
    }

    private Map<String, List<TrendPoint>> trends(UUID projectId, List<IssueGroup> issues) {
        Instant now = Instant.now();
        try (var _ = Monitoring.startSpan("loading hourly trends")) {
            return exceptionReads.hourlyTrends(new Window(projectId, now.minus(TREND), now),
                    issues.stream().map(IssueGroup::exceptionHash).toList());
        }
    }

    public IssueDetailResponse get(UUID projectId, String hash, PageRequest page) {
        ExceptionReads.Occurrences found;
        try (var _ = Monitoring.startSpan("loading exception by hash")) {
            found = exceptionReads.ofHash(projectId, hash, page.toPage()).orElseThrow(IssueService::notFound);
        }
        IssueResponse issue = IssueResponse.of(found.group());
        PageResponse<ExceptionResponse> occurrences = PageResponse.of(
                new Page<>(found.rows(), found.group().count()).map(ExceptionResponse::of), page);
        if (found.rows() == null || found.rows().isEmpty()) {
            return new IssueDetailResponse(issue, occurrences.data(), occurrences.pagination(), null, null, null);
        }
        ExceptionStackTrace newest = found.rows().getFirst();
        return new IssueDetailResponse(issue, occurrences.data(), occurrences.pagination(),
                recordingReader.ofException(projectId, newest.id()), exceptionOwners.of(newest), newest.sessionId());
    }

    public ExceptionDetailResponse getOccurrence(UUID projectId, UUID id, @Nullable Instant recordedAt) {
        ExceptionStackTrace exception;
        try (var _ = Monitoring.startSpan("loading exception by id")) {
            exception = Lookup.near(recordedAt, at -> exceptionReads.find(projectId, id, at))
                    .orElseThrow(IssueService::notFound);
        }
        return new ExceptionDetailResponse(ExceptionResponse.of(exception), exceptionOwners.of(exception), exception.sessionId(),
                recordingReader.ofException(projectId, id));
    }

    private static ApiException notFound() {
        return ApiException.notFound("Exception not found");
    }

    public ArchiveResponse archive(UUID projectId, int userId, ArchiveRequest request) {
        List<String> hashes = checked(request.hashes(), "archived");
        exceptionReads.archive(projectId, hashes);
        int resolved = request.resolvePages() ? db.transaction(() -> pager.resolveIssuePages(projectId, hashes, userId)) : 0;
        return new ArchiveResponse(hashes.size(), resolved);
    }

    /** Returns how many issues that were. */
    public int unarchive(UUID projectId, UnarchiveRequest request) {
        List<String> hashes = checked(request.hashes(), "unarchived");
        exceptionReads.unarchive(projectId, hashes);
        return hashes.size();
    }

    private static List<String> checked(@Nullable List<String> hashes, String action) {
        if (hashes == null || hashes.isEmpty()) {
            throw ApiException.badRequest("hashes array is required");
        }
        if (hashes.size() > MAX_HASHES) {
            throw ApiException.invalid("a maximum of " + MAX_HASHES + " issues can be " + action + " at once");
        }
        return hashes;
    }
}
