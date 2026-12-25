package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.RecordingResponse;
import com.tracewayapp.traceway.dto.telemetry.SessionDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.SessionExceptionResponse;
import com.tracewayapp.traceway.dto.telemetry.SessionListRequest;
import com.tracewayapp.traceway.dto.telemetry.SessionResponse;
import com.tracewayapp.traceway.dto.telemetry.SessionTimelineResponse;
import com.tracewayapp.traceway.dto.telemetry.SuggestionsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.RecordingReason;
import com.tracewayapp.traceway.models.telemetry.Session;
import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.Breadcrumbs;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.telemetry.LogReads;
import com.tracewayapp.traceway.repositories.telemetry.SessionEnd;
import com.tracewayapp.traceway.repositories.telemetry.SessionReads;
import com.tracewayapp.traceway.repositories.telemetry.SpanReads;
import com.tracewayapp.traceway.repositories.transactional.SdkConfigRepository;
import com.tracewayapp.traceway.services.recordings.RecordingReader;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/** The sessions of a project, with their replays and breadcrumbs. */
@Service
public class SessionService {
    /** A session lasts at most about an hour; the timeline leaves room for clock skew. */
    private static final Duration MAX_TIMELINE = Duration.ofHours(3);

    private final SessionReads sessionReads;
    private final ExceptionReads exceptionReads;
    private final LogReads logReads;
    private final SpanReads spanReads;
    private final RecordingReader recordingReader;
    private final SdkConfigRepository sdkConfigRepository;
    private final SuggestionService suggestionService;

    SessionService(SessionReads sessionReads, ExceptionReads exceptionReads, LogReads logReads, SpanReads spanReads,
            RecordingReader recordingReader, SdkConfigRepository sdkConfigRepository, SuggestionService suggestionService) {
        this.sessionReads = sessionReads;
        this.exceptionReads = exceptionReads;
        this.logReads = logReads;
        this.spanReads = spanReads;
        this.recordingReader = recordingReader;
        this.sdkConfigRepository = sdkConfigRepository;
        this.suggestionService = suggestionService;
    }

    /** What a Data Collection rule keeps in its settings, as far as sessions go. */
    private record RuleSettings(@Nullable List<@Nullable Trigger> triggers) {
        record Trigger(String id) {}
    }

    public Page<Session> list(UUID projectId, SessionListRequest request) {
        List<AttributeFilter> filters = filters(projectId, request).orElse(null);
        if (filters == null) {
            return new Page<>(List.of(), 0);
        }
        Page<Session> found;
        try (var _ = Monitoring.startSpan("loading sessions")) {
            found = sessionReads.list(request.list().window(projectId), request.list().search(), filters, request.list().page(),
                    request.list().order());
        }
        return new Page<>(withReasons(projectId, found.rows()), found.total());
    }

    /** What the sessions of the list can be filtered by further. */
    public SuggestionsResponse suggest(UUID projectId, SessionListRequest request, FilterSuggestion wanted) {
        return filters(projectId, request).map(filters -> suggestionService.suggest(wanted, request.list().period(),
                () -> sessionReads.suggest(request.list().window(projectId), request.list().search(), filters, wanted)))
                .orElse(new SuggestionsResponse(List.of()));
    }

    /** Empty when no session can match: a rule without triggers recorded none. */
    private Optional<List<AttributeFilter>> filters(UUID projectId, SessionListRequest request) {
        List<AttributeFilter> filters = new ArrayList<>(AttributeFilters.withKeys(request.attributeFilters()));
        if (!request.triggerId().isEmpty()) {
            filters.add(recordedBy(request.triggerId()));
        }
        if (request.ruleId() != 0) {
            List<String> triggers = triggersOfRule(projectId, request.ruleId());
            if (triggers.isEmpty()) {
                return Optional.empty();
            }
            filters.add(recordedBy(String.join(",", triggers)));
        }
        return Optional.of(filters);
    }

    private static AttributeFilter recordedBy(String triggers) {
        return new AttributeFilter(SessionReads.RECORDING_TRIGGER, triggers, false, false);
    }

    /**
     * The triggers a Data Collection rule defines. A session is tied to a rule through the trigger that recorded it: the SDK
     * reports the trigger, not the rule it came from.
     */
    private List<String> triggersOfRule(UUID projectId, long ruleId) {
        RawJson settings = sdkConfigRepository.findRule(projectId, ruleId)
                .orElseThrow(() -> ApiException.invalid("The rule to filter by no longer exists")).settings();
        try {
            RuleSettings decoded = RawJson.decode(settings, RuleSettings.class);
            return decoded.triggers == null ? List.of() : decoded.triggers.stream().filter(Objects::nonNull)
                    .map(RuleSettings.Trigger::id).filter(id -> !id.isEmpty() && !id.contains(",")).toList();
        } catch (JacksonException e) {
            return List.of();
        }
    }

    private @Nullable List<Session> withReasons(UUID projectId, @Nullable List<Session> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return sessions;
        }
        Map<UUID, List<RecordingReason>> reasons = sessionReads.reasons(projectId, sessions.stream().map(Session::id).toList());
        return sessions.stream().map(session -> session.withReasons(reasons.get(session.id()))).toList();
    }

    /** Every reason a session of the project was recorded for. */
    public List<RecordingReason> recordingReasons(UUID projectId) {
        return sessionReads.reasons(projectId);
    }

    public SessionDetailResponse get(UUID projectId, UUID id, @Nullable Instant startedAt) {
        Session session = find(projectId, id, startedAt);
        List<SessionExceptionResponse> exceptions;
        try (var _ = Monitoring.startSpan("loading session exceptions")) {
            exceptions = exceptionReads.ofSession(projectId, id, session.startedAt()).stream()
                    .filter(exception -> !exception.recordedAt().isAfter(session.cutoffAt()))
                    .map(SessionExceptionResponse::of).toList();
        }
        return new SessionDetailResponse(SessionResponse.of(withReasons(projectId, List.of(session)).getFirst()), exceptions);
    }

    private Session find(UUID projectId, UUID id, @Nullable Instant startedAt) {
        try (var _ = Monitoring.startSpan("loading session")) {
            return Lookup.near(startedAt, at -> sessionReads.find(projectId, id, at))
                    .orElseThrow(() -> ApiException.notFound("Session not found"));
        }
    }

    public RecordingResponse recording(UUID projectId, UUID id, @Nullable Instant startedAt) {
        Session session = find(projectId, id, startedAt);
        List<SessionRecording> segments;
        try (var _ = Monitoring.startSpan("loading session segments")) {
            segments = sessionReads.recordingOfSession(projectId, id, session.startedAt());
        }
        try (var _ = Monitoring.startSpan("reading session segments")) {
            return recordingReader.of(onePerFile(SessionEnd.segmentsUntil(segments, session.cutoffAt())),
                    RecordingReader.Limits.DEFAULT);
        }
    }

    /**
     * A retried upload, or a segment uploaded both as an exception's clip and as part of the session, adds a second row for
     * the same file, which would replay twice.
     */
    private static List<SessionRecording> onePerFile(List<SessionRecording> segments) {
        Set<String> seen = new HashSet<>();
        return segments.stream().filter(segment -> seen.add(segment.filePath())).toList();
    }

    /**
     * What a session did in a time window: its console lines, navigation, clicks and app events come from log records, its
     * requests from spans.
     *
     * @param anchor the end of the window that counts when there is more than one read returns: {@code end} for the moments
     *     before an exception, {@code start} for a whole session
     */
    public SessionTimelineResponse timeline(UUID projectId, UUID id, @Nullable Instant from, @Nullable Instant to,
            String anchor) {
        if (from == null || to == null || to.isBefore(from)) {
            throw ApiException.badRequest("from and to must be RFC 3339 times, from before to");
        }
        if (Duration.between(from, to).compareTo(MAX_TIMELINE) > 0) {
            throw ApiException.invalid("the timeline window can span at most 3 hours");
        }
        boolean newest = switch (anchor) {
            case "start" -> false;
            case "end" -> true;
            default -> throw ApiException.badRequest("anchor must be start or end");
        };
        Breadcrumbs query = new Breadcrumbs(projectId, id.toString(), from, to, Breadcrumbs.LIMIT, newest);
        return SessionTimeline.of(query, logReads.ofSession(query), spanReads.sessionRequests(query));
    }
}
