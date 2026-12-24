package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.binding.GoType;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.sdkconfig.SdkConfigRepository;
import com.tracewayapp.traceway.telemetry.model.SessionRecording;
import com.tracewayapp.traceway.telemetry.read.AttributeFilter;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.RecordingReason;
import com.tracewayapp.traceway.telemetry.read.Session;
import com.tracewayapp.traceway.telemetry.read.SessionEnd;
import com.tracewayapp.traceway.telemetry.read.SessionReads;
import com.tracewayapp.traceway.telemetry.read.SortOrder;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Pagination;
import com.tracewayapp.traceway.util.Uuids;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** {@code session.controller.go}, {@code session_detail.controller.go}. */
final class SessionController {
    private SessionController() {}

    private static final int MAX_TRIGGER_ID = 64;

    /** @param ruleId narrows the list to sessions recorded by a trigger of that Data Collection rule */
    record SessionSearchRequest(String triggerId, @GoType("int") long ruleId, Instant fromDate, Instant toDate, String orderBy,
                                String sortDirection, String search, List<AttributeFilter> attributeFilters,
                                Pagination.Body pagination) {
        SessionSearchRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record ExceptionInfo(UUID id, String exceptionHash, String stackTrace, String recordedAt, boolean isMessage) {}

    record Detail(Session session, List<ExceptionInfo> exceptions) {}

    private record RuleSettings(List<Trigger> triggers) {
        record Trigger(String id) {}
    }

    static void list(Ctx c) {
        SessionSearchRequest request = Requests.bind(c, SessionSearchRequest.class);
        if (request == null) {
            return;
        }
        UUID projectId = AuthContext.projectId(c);
        List<AttributeFilter> filters = new ArrayList<>(Requests.withKeys(request.attributeFilters));
        if (GoStrings.utf8Length(request.triggerId) > MAX_TRIGGER_ID) {
            c.json(422, GoJson.error("Invalid trigger ID"));
            return;
        }
        if (!request.triggerId.isEmpty()) {
            filters.add(recordedBy(request.triggerId));
        }
        Page.Request page = Requests.page(request.pagination);
        if (request.ruleId != 0) {
            Optional<List<String>> triggers = ruleTriggers(projectId, request.ruleId);
            if (triggers.isEmpty()) {
                c.json(422, GoJson.error("The rule to filter by no longer exists"));
                return;
            }
            // A rule without triggers recorded no session.
            if (triggers.get().isEmpty()) {
                c.json(200, Requests.answer(new Page<Session>(List.of(), 0), page));
                return;
            }
            filters.add(recordedBy(String.join(",", triggers.get())));
        }
        Page<Session> sessions = Failed.within("loading sessions", "error loading sessions",
                () -> SessionReads.get().list(new Window(projectId, request.fromDate, request.toDate), request.search, filters, page,
                        new SortOrder(request.orderBy, request.sortDirection)));
        c.json(200, Requests.answer(new Page<>(withReasons(projectId, sessions.rows()), sessions.total()), page));
    }

    private static AttributeFilter recordedBy(String triggers) {
        return new AttributeFilter(SessionReads.RECORDING_TRIGGER, triggers, false, false);
    }

    /**
     * The triggers a Data Collection rule defines, empty when there is no such rule. A session is tied to a rule through the
     * trigger that recorded it: the SDK reports the trigger, not the rule it came from.
     */
    private static Optional<List<String>> ruleTriggers(UUID projectId, long ruleId) {
        return Db.transaction(tx -> SdkConfigRepository.get().findRule(tx, projectId, ruleId))
                .map(rule -> triggers(rule.settings()));
    }

    private static List<String> triggers(RawJson settings) {
        try {
            RuleSettings decoded = RawJson.decode(settings, RuleSettings.class);
            return decoded.triggers == null ? List.of() : decoded.triggers.stream().filter(Objects::nonNull)
                    .map(RuleSettings.Trigger::id).filter(id -> !id.isEmpty() && !id.contains(",")).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static List<Session> withReasons(UUID projectId, List<Session> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return sessions;
        }
        Map<UUID, List<RecordingReason>> reasons =
                SessionReads.get().reasons(projectId, sessions.stream().map(Session::id).toList());
        return sessions.stream().map(session -> session.withReasons(reasons.get(session.id()))).toList();
    }

    static void recordingReasons(Ctx c) {
        c.json(200, GoJson.h("reasons", SessionReads.get().reasons(AuthContext.projectId(c))));
    }

    private static UUID sessionId(Ctx c) {
        UUID id = Uuids.parse(c.param("sessionId"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid sessionId"));
        }
        return id;
    }

    static void detail(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        UUID id = sessionId(c);
        if (id == null) {
            return;
        }
        Optional<Session> found = Failed.within("loading session", "error loading session",
                () -> Requests.findNear(c, at -> SessionReads.get().find(projectId, id, at)));
        if (found.isEmpty()) {
            c.json(404, GoJson.error("Session not found"));
            return;
        }
        Session session = found.get();
        List<ExceptionInfo> exceptions = Failed.within("loading session exceptions", "error loading session exceptions",
                        () -> ExceptionReads.get().ofSession(projectId, id, session.startedAt())).stream()
                .filter(exception -> !exception.recordedAt().isAfter(session.cutoffAt()))
                .map(exception -> new ExceptionInfo(exception.id(), exception.exceptionHash(), exception.stackTrace(),
                        Requests.seconds(exception.recordedAt()), exception.isMessage())).toList();
        c.json(200, new Detail(withReasons(projectId, List.of(session)).getFirst(), exceptions));
    }

    static void recording(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        UUID id = sessionId(c);
        if (id == null) {
            return;
        }
        Instant startedAt = Requests.time(c.query("startedAt"));
        Optional<Session> found = Failed.within("loading session", "error loading session",
                () -> Requests.findNear(startedAt, at -> SessionReads.get().find(projectId, id, at)));
        if (found.isEmpty()) {
            c.json(404, GoJson.error("Session not found"));
            return;
        }
        Session session = found.get();
        List<SessionRecording> segments = onePerFile(SessionEnd.segmentsUntil(
                Failed.within("loading session segments", "error loading session segments",
                        () -> SessionReads.get().recordingOfSession(projectId, id, session.startedAt())), session.cutoffAt()));
        c.json(200, Failed.within("reading session segments", "error reading session segments",
                () -> Recordings.of(segments, Recordings.Limits.DEFAULT)));
    }

    /**
     * A retried upload, or a segment uploaded both as an exception's clip and as part of the session, adds a second row for
     * the same file, which would replay twice.
     */
    static List<SessionRecording> onePerFile(List<SessionRecording> segments) {
        Set<String> seen = new HashSet<>();
        return segments.stream().filter(segment -> seen.add(segment.filePath())).toList();
    }
}
