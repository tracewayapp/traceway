package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoInt;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import com.tracewayapp.traceway.util.GoQuote;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Issues: groups of exceptions, and their occurrences. */
final class ExceptionTools {
    static final List<Tool> READ = List.of(
            Tool.of("list_exceptions", Effect.READ, """
                    List grouped exceptions (error groups) in a time window. Groups are keyed by a 16-hex-char \
                    hash of the normalized stack trace and carry count, firstSeen/lastSeen, and an hourly trend. \
                    firstSeen right after a deploy points at that release. Empty data is not an error: widen the \
                    window or check the project.""",
                    ListExceptions.class, ListExceptionsResponse.class, ExceptionTools::list),
            Tool.of("get_exception", Effect.READ, """
                    Get one exception group by its 16-hex hash: the representative stack trace plus paginated \
                    occurrences, each with recordedAt, attributes, and optional traceId/spanId/sessionId, plus \
                    relatedEntity: the endpoint, task or AI trace the newest occurrence happened in (its id and \
                    recordedAt feed the by-id tools, its traceId feeds get_trace). A hash can bundle several \
                    distinct errors that share top frames: when debugging, anchor on the most recent occurrence, \
                    not the group; distinct first stack lines mean distinct bugs. Capture each occurrence's id \
                    together with its recordedAt for the by-id drill-in tools.""",
                    GetException.class, GetExceptionResponse.class, ExceptionTools::get),
            Tool.of("get_exception_occurrence", Effect.READ, """
                    Get a single exception occurrence by UUID, including its traceId, its relatedEntity (the \
                    endpoint, task or AI trace it happened in), its sessionId and session recording reference. \
                    Prefer this over get_exception when you already hold the occurrence id and its timestamp \
                    (dashboard URL path + ?t= param, or a notification's Exception ID + Occurred at).""",
                    GetOccurrence.class, ExceptionByIdResponse.class, ExceptionTools::occurrence));

    static final List<Tool> WRITE = List.of(
            Tool.of("archive_exceptions", Effect.IDEMPOTENT, """
                    Archive exception groups by hash so they leave the default issue list. MUTATING (reversible \
                    via unarchive_exceptions). Only call when the user explicitly asked to archive; \
                    investigating or debugging an error never implies archiving it.""",
                    Archive.class, ArchiveResult.class, (call, in) -> setArchived(call, in, "archive", "archived")),
            Tool.of("unarchive_exceptions", Effect.IDEMPOTENT, """
                    Unarchive previously archived exception groups by hash. MUTATING. Only call when the user \
                    explicitly asked for it.""",
                    Archive.class, ArchiveResult.class, (call, in) -> setArchived(call, in, "unarchive", "unarchived")));

    static final Pattern HASH = Pattern.compile("[0-9a-f]{16}");

    private static final String PATH = "/api/exception-stack-traces";
    private static final List<String> SEARCH_TYPES = List.of("text", "regex");
    private static final List<String> ORDER_BY = List.of("lastSeen", "firstSeen", "count");

    private ExceptionTools() {}

    @ToolInput
    @GoStruct("mcpserver.listExceptionsIn")
    record ListExceptions(
            @Embedded ProjectIn project,
            @Embedded TimeRangeIn range,
            @Embedded PageIn paging,
            @Description("Free-text filter over stack traces.") String search,
            @Description("How to interpret search: text (default) or regex.") String searchType,
            @Description("Sort field: lastSeen (default), firstSeen, or count.") String orderBy,
            @Description("Include archived exception groups.") boolean includeArchived) {}

    record ListExceptionsResponse(
            List<ExceptionGroup> data,
            Pagination pagination) {}

    record ExceptionGroup(
            String exceptionHash,
            String stackTrace,
            OffsetDateTime firstSeen,
            OffsetDateTime lastSeen,
            @GoInt(GoInt.Width.UINT64) long count,
            @OmitEmpty List<ExceptionTrendPoint> hourlyTrend) {}

    record ExceptionTrendPoint(
            OffsetDateTime timestamp,
            @GoInt(GoInt.Width.UINT64) long count) {}

    private static ListExceptionsResponse list(ToolCall call, ListExceptions in) throws ToolException, ApiException {
        String path = in.project.path(PATH);
        Fields body = Fields.of(in.range.resolve(), in.paging.resolve())
                .setUnlessEmpty("search", in.search)
                .set("searchType", ToolCall.oneOf("search_type", in.searchType, "text", SEARCH_TYPES))
                .orderBy(ToolCall.oneOf("order_by", in.orderBy, "lastSeen", ORDER_BY))
                .setUnlessEmpty("includeArchived", in.includeArchived);
        return call.api().post(path, body, ListExceptionsResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.getExceptionIn")
    record GetException(
            @Embedded ProjectIn project,
            @Embedded PageIn paging,
            @Description("""
                    The exception group's hash: 16 hex characters, from list_exceptions or the /issues/<hash> \
                    dashboard URL path.""")
            @Required String hash) {}

    record GetExceptionResponse(
            @Nullable ExceptionGroup group,
            List<ExceptionStackTrace> occurrences,
            Pagination pagination,
            @OmitEmpty @Nullable RelatedEntity relatedEntity) {}

    record ExceptionStackTrace(
            UUID id,
            String exceptionHash,
            String stackTrace,
            OffsetDateTime recordedAt,
            @OmitEmpty String traceId,
            @OmitEmpty String spanId,
            @OmitEmpty String traceType,
            @OmitEmpty String serverName,
            @OmitEmpty String appVersion,
            @OmitEmpty boolean isMessage,
            @OmitEmpty Map<String, String> attributes,
            @OmitEmpty @Nullable UUID sessionId) {}

    record RelatedEntity(
            String traceType,
            UUID id,
            String name,
            @GoInt(GoInt.Width.INT16) long statusCode,
            long duration,
            OffsetDateTime recordedAt,
            String traceId) {}

    private static GetExceptionResponse get(ToolCall call, GetException in) throws ToolException, ApiException {
        String project = in.project.id();
        PageIn.Page page = in.paging.resolve();
        if (!HASH.matcher(in.hash).matches()) {
            throw ToolException.usage("invalid hash " + GoQuote.quote(in.hash) + ": must be 16 lowercase hex characters, from"
                    + " list_exceptions or an /issues/<hash> dashboard URL");
        }
        return call.api().post(ToolCall.in(project, PATH + "/" + in.hash), GoJson.h("pagination", page), GetExceptionResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.getExceptionOccurrenceIn")
    record GetOccurrence(
            @Embedded ProjectIn project,
            @Description("""
                    The occurrence's UUID, from a dashboard URL path, a notification's Exception ID, or a \
                    get_exception occurrence.""")
            @Required String id,
            @Description("""
                    REQUIRED for a fast lookup: the record's timestamp, RFC3339. Approximate is fine (within \
                    24h). Recover it from the dashboard URL's ?t= param, an occurrence's recordedAt, or a \
                    notification's Occurred at; see traceway://knowledge/timestamps. Never pass the current time \
                    for an old record.""")
            @Required String recordedAt) {}

    record ExceptionByIdResponse(
            @Nullable ExceptionStackTrace exception,
            @OmitEmpty @Nullable RelatedEntity relatedEntity,
            @OmitEmpty @Nullable UUID sessionId,
            @OmitEmpty RawJson sessionRecording) {}

    private static ExceptionByIdResponse occurrence(ToolCall call, GetOccurrence in) throws ToolException, ApiException {
        return RecordLookup.read(call, in.project, PATH + "/by-id/", in.id, in.recordedAt, ExceptionByIdResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.archiveIn")
    record Archive(
            @Embedded ProjectIn project,
            @Description("Exception group hashes (16 hex characters each) to act on.")
            @Required List<String> hashes) {}

    record ArchiveResult(
            String status,
            List<String> hashes) {}

    private static ArchiveResult setArchived(ToolCall call, Archive in, String action, String done)
            throws ToolException, ApiException {
        String path = in.project.path(PATH + "/" + action);
        if (in.hashes == null || in.hashes.isEmpty()) {
            throw ToolException.usage("hashes must contain at least one exception hash");
        }
        call.api().send("POST", path, GoJson.h("hashes", in.hashes));
        return new ArchiveResult(done, in.hashes);
    }
}
