package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The reads over exceptions_v2, and the archive flags of its issues. */
public interface ExceptionReads {
    static ExceptionReads get() {
        return Repositories.get(ExceptionReads.class);
    }

    record TrendPoint(Instant timestamp, long count) {}

    /** The occurrences that share a hash: an issue. */
    record Group(String exceptionHash, String stackTrace, Instant lastSeen, Instant firstSeen, long count,
                 @OmitEmpty List<TrendPoint> hourlyTrend) {
        public Group withTrend(List<TrendPoint> trend) {
            return new Group(exceptionHash, stackTrace, lastSeen, firstSeen, count, trend);
        }
    }

    /** {@code type} is issues, messages or anything else for both. */
    record Search(String text, String type, boolean includeArchived) {}

    record Occurrences(Group group, List<ExceptionStackTrace> rows) {}

    long count(Window window);

    boolean exists(Window window);

    /** {@code orderBy} is last_seen, first_seen or count, with {@code _asc} behind it for the smallest first. */
    Page<Group> grouped(Window window, Search search, Page.Request page, String orderBy);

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
