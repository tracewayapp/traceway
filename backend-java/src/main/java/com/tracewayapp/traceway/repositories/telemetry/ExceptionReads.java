package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.IssueGroup;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.TrendPoint;
import com.tracewayapp.traceway.models.telemetry.search.IssueSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The reads over exceptions_v2, and the archive flags of its issues. */
public interface ExceptionReads {
    record Occurrences(IssueGroup group, List<ExceptionStackTrace> rows) {}

    long count(Window window);

    boolean exists(Window window);

    /** {@code orderBy} is last_seen, first_seen or count, with {@code _asc} behind it for the smallest first. */
    Page<IssueGroup> grouped(Window window, IssueSearch search, Page.Request page, String orderBy);

    /** An issue with a page of its occurrences, newest first. */
    Optional<Occurrences> ofHash(UUID projectId, String hash, Page.Request page);

    List<TimePoint> countOverTime(Window window, int intervalMinutes);

    /** Occurrences per hour of each hash; a hash without any is missing. */
    Map<String, List<TrendPoint>> hourlyTrends(Window window, Collection<String> hashes);

    void archive(UUID projectId, Collection<String> hashes);

    void unarchive(UUID projectId, Collection<String> hashes);

    /** Looks within a day of {@code recordedAt}, or everywhere when it is null; oldest first. */
    List<ExceptionStackTrace> ofTrace(UUID projectId, String traceId, Instant recordedAt);

    /** The errors of a trace in any of the projects, without messages, oldest first. */
    List<ExceptionStackTrace> errorsOfTrace(String traceId, List<UUID> projectIds, Instant recordedAt);

    Optional<ExceptionStackTrace> find(UUID projectId, UUID id, Instant recordedAt);

    /** The errors and messages of a session, oldest first. */
    List<ExceptionStackTrace> ofSession(UUID projectId, UUID sessionId, Instant startedAt);
}
