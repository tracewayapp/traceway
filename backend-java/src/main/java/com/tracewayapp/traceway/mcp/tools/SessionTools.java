package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.KeepNull;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Uuids;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Sessions of browsers and mobile apps. */
final class SessionTools {
    static final List<Tool> READ = List.of(
            Tool.of("list_sessions", Effect.READ, """
                    List the user sessions (browser and mobile apps) that started in a window, newest first: \
                    each with its id and startedAt (the get_session inputs), duration (nanoseconds), app \
                    version, attributes such as the user id, and hasRecording for a replay. search matches the \
                    session id, client IP or an attribute value. Empty data is not an error: widen the window or \
                    check the project.""",
                    ListSessions.class, ListSessionsResponse.class, SessionTools::list),
            Tool.of("get_session", Effect.READ, """
                    Get one user session by id plus the exceptions that fired during it. Session replay stays in \
                    the dashboard. Pass started_at when you have it (sessions are partitioned by start time; a \
                    list_sessions row's startedAt or a linked occurrence's recordedAt works); without it the \
                    start is looked up among the sessions of the last 30 days first.""",
                    GetSession.class, SessionDetailResponse.class, SessionTools::get));

    private static final String PATH = "/api/sessions";
    private static final List<String> ORDER_BY = List.of("startedAt", "duration");
    private static final int START_LOOKBACK_DAYS = 30;

    private SessionTools() {}

    @ToolInput
    @GoStruct("mcpserver.listSessionsIn")
    record ListSessions(
            @Embedded ProjectIn project,
            @Embedded TimeRangeIn range,
            @Embedded PageIn paging,
            @Description("Match the session id, the client IP or an attribute value such as a user id or email.")
            String search,
            @Description("Sort field: startedAt (default) or duration.") String orderBy,
            @Description("asc or desc (default).") String sortDirection) {}

    record ListSessionsResponse(
            List<SessionListItem> data,
            Pagination pagination) {}

    record SessionListItem(
            @Embedded Session session,
            @OmitEmpty List<SessionRecordingReason> recordingReasons) {}

    record Session(
            UUID id,
            UUID projectId,
            OffsetDateTime startedAt,
            @OmitEmpty @KeepNull OffsetDateTime endedAt,
            long duration,
            String clientIP,
            Map<String, String> attributes,
            String appVersion,
            String serverName,
            @OmitEmpty String traceId,
            boolean hasRecording) {}

    record SessionRecordingReason(
            String triggerId,
            String name,
            String sequence,
            String revision,
            OffsetDateTime firedAt) {}

    private static ListSessionsResponse list(ToolCall call, ListSessions in) throws ToolException, ApiException {
        String path = in.project.path(PATH);
        Fields body = Fields.of(in.range.resolve(), in.paging.resolve())
                .setUnlessEmpty("search", Strings.trimSpace(in.search))
                .orderBy(ToolCall.oneOf("order_by", in.orderBy, "startedAt", ORDER_BY))
                .set("sortDirection", ToolCall.oneOf("sort_direction", in.sortDirection, "desc", LogTools.SORT_DIRECTIONS));
        return call.api().post(path, body, ListSessionsResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.getSessionIn")
    record GetSession(
            @Embedded ProjectIn project,
            @Description("""
                    The session's UUID, from list_sessions, a dashboard /sessions/<sessionId> URL or an \
                    occurrence's sessionId.""")
            @Required String id,
            @Description("""
                    The session's start time, RFC3339 (sessions are partitioned by start, not recording time): a \
                    list_sessions row's startedAt, or a linked occurrence's recordedAt (within 24h is fine). \
                    When omitted, the start is looked up among the sessions of the last 30 days first. Never \
                    pass the current time for an old session.""")
            String startedAt) {}

    record SessionDetailResponse(
            @KeepNull Session session,
            List<SessionLinkedException> exceptions) {}

    record SessionLinkedException(
            UUID id,
            String exceptionHash,
            String stackTrace,
            String recordedAt,
            boolean isMessage) {}

    private record StartedAt(@KeepNull OffsetDateTime startedAt) {}

    private static SessionDetailResponse get(ToolCall call, GetSession in) throws ToolException, ApiException {
        String project = in.project.id();
        ToolCall.uuid("id", in.id);
        OffsetDateTime startedAt = Strings.trimSpace(in.startedAt).isEmpty()
                ? start(call, project, in.id) : ToolCall.timestamp("started_at", in.startedAt);
        return call.api().post(ToolCall.in(project, PATH + "/" + ToolCall.segment(in.id)),
                new StartedAt(startedAt), SessionDetailResponse.class);
    }

    /**
     * When a session started, for a caller who only holds its id. The list searches ids, so one bounded query replaces
     * a scan of every session.
     */
    private static OffsetDateTime start(ToolCall call, String project, String id) throws ToolException, ApiException {
        UUID wanted = Uuids.parse(id);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Fields body = Fields.of(new TimeRangeIn.Window(now.minusDays(START_LOOKBACK_DAYS), now), new PageIn.Page(1, 10))
                .set("search", wanted.toString());
        ListSessionsResponse found = call.api().post(ToolCall.in(project, PATH), body, ListSessionsResponse.class);
        for (SessionListItem item : found.data == null ? List.<SessionListItem>of() : found.data) {
            if (item.session.id.equals(wanted)) {
                return item.session.startedAt;
            }
        }
        throw ToolException.usage("no session " + id + " started in the last 30 days: pass started_at for an older session,"
                + " or check project_id");
    }
}
