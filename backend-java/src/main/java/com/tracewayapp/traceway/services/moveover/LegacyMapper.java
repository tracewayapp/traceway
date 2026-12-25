package com.tracewayapp.traceway.services.moveover;

import com.tracewayapp.traceway.models.moveover.LegacyException;
import com.tracewayapp.traceway.models.moveover.LegacySpan;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.util.Uuid5;
import com.tracewayapp.traceway.util.Uuids;
import io.opentelemetry.proto.trace.v1.Span.SpanKind;
import io.opentelemetry.proto.trace.v1.Status.StatusCode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Turns rows of the old trace tables into V2 rows. An endpoint, task or AI call also becomes the span it is in V2. */
public final class LegacyMapper {
    record Moved<T>(T entity, SpanWrite span) {}

    private static final String IDENTITY_PREFIX = "traceway.otel.";
    static final String TRACE_ID_ATTRIBUTE = "traceway.otel.trace_id";
    private static final String PADDING = "0".repeat(16);

    private LegacyMapper() {}

    static Moved<Endpoint> endpoint(Endpoint row) {
        UUID id = id(row.id(), row.projectId(), row.recordedAt(), row.duration(), row.endpoint());
        String spanId = spanId(row.spanId());
        Endpoint entity = new Endpoint(id, row.projectId(), row.endpoint(), row.duration(), row.recordedAt(), row.statusCode(),
                row.bodySize(), row.clientIP(), withoutIdentity(row.attributes()), row.appVersion(), row.serverName(),
                traceId(row.attributes(), row.traceId(), id), spanId.isEmpty() ? hex(id) : spanId, "", row.isStream(), row.isRoot());
        return new Moved<>(entity, new SpanWrite(row.projectId(), entity.traceId(), entity.spanId(), "", row.endpoint(),
                row.recordedAt(), row.duration(), SpanKind.SPAN_KIND_SERVER_VALUE,
                row.statusCode() >= 500 ? StatusCode.STATUS_CODE_ERROR_VALUE : StatusCode.STATUS_CODE_UNSET_VALUE,
                row.serverName(), "", entity.attributes(), null, null));
    }

    static Moved<Task> task(Task row) {
        UUID id = id(row.id(), row.projectId(), row.recordedAt(), row.duration(), row.taskName());
        String spanId = spanId(row.spanId());
        boolean otel = !spanId.isEmpty();
        // The old ingest recorded an OTel task at its end. V2 records everything at its span's start.
        Instant start = otel ? row.recordedAt().minusNanos(row.duration()) : row.recordedAt();
        Task entity = new Task(id, row.projectId(), row.taskName(), row.duration(), start, row.clientIP(),
                withoutIdentity(row.attributes()), row.appVersion(), row.serverName(), traceId(row.attributes(), row.traceId(), id),
                otel ? spanId : hex(id), "", row.isRoot());
        return new Moved<>(entity, new SpanWrite(row.projectId(), entity.traceId(), entity.spanId(), "", row.taskName(), start,
                row.duration(), otel ? SpanKind.SPAN_KIND_CONSUMER_VALUE : SpanKind.SPAN_KIND_INTERNAL_VALUE,
                StatusCode.STATUS_CODE_UNSET_VALUE, row.serverName(), "", entity.attributes(), null, null));
    }

    /**
     * The old table kept no span id. A call below the root was stored under its span id. The root was stored under the trace
     * id, which serves as its span id here: it only has to be the same on the row and on the span.
     */
    static Moved<AiTrace> aiTrace(AiTrace row) {
        UUID id = id(row.id(), row.projectId(), row.recordedAt(), row.duration(), row.traceName());
        AiTrace entity = new AiTrace(id, row.projectId(), row.recordedAt(), row.duration(), row.statusCode(), row.model(),
                row.responseModel(), row.provider(), row.operation(), row.inputTokens(), row.outputTokens(), row.totalTokens(),
                row.cachedTokens(), row.reasoningTokens(), row.inputCost(), row.outputCost(), row.totalCost(), row.traceName(),
                row.userId(), row.finishReason(), row.serverName(), row.appVersion(), row.storageKey(),
                withoutIdentity(row.attributes()), traceId(row.attributes(), row.traceId(), id), spanId(id.toString()), "",
                row.isRoot(), row.conversationId(), row.toolCallCount(), row.toolNames(), row.flagged(), row.flaggedTerms());
        return new Moved<>(entity, new SpanWrite(row.projectId(), entity.traceId(), entity.spanId(), "", row.traceName(),
                row.recordedAt(), row.duration(), SpanKind.SPAN_KIND_CLIENT_VALUE, StatusCode.STATUS_CODE_UNSET_VALUE,
                row.serverName(), "", entity.attributes(), null, null));
    }

    /**
     * Puts an exception on its owner's span. The old row named the owner, not the span it happened on, and the owner's span is
     * where a detail page and the issue page look first.
     */
    static ExceptionStackTrace exception(LegacyException legacy, OwnerIndex owners) {
        ExceptionStackTrace row = legacy.row();
        UUID ownerId = Uuids.parse(row.traceId());
        OwnerIndex.Owner owner = ownerId == null ? null : owners.nearest(row.projectId(), ownerId, row.recordedAt());
        if (owner != null) {
            return moved(row, owner.traceId(), owner.spanId(), row.traceType());
        }
        if (ownerId == null || Uuids.isNil(ownerId)) {
            String distributed = normalized(legacy.distributedTraceId());
            return moved(row, isTraceId(distributed) ? distributed : "", "", "");
        }
        return moved(row, hex(ownerId), "", "");
    }

    private static ExceptionStackTrace moved(ExceptionStackTrace row, String traceId, String spanId, String traceType) {
        return new ExceptionStackTrace(row.id(), row.projectId(), traceId, spanId, traceType, row.exceptionHash(), row.stackTrace(),
                row.recordedAt(), withoutIdentity(row.attributes()), row.appVersion(), row.serverName(), row.isMessage(),
                row.sessionId());
    }

    static SpanWrite span(LegacySpan row, OwnerIndex owners) {
        String run = hex(id(row.ownerId(), row.projectId(), row.recordedAt(), 0, ""));
        OwnerIndex.Owner owner = owners.nearest(row.projectId(), row.ownerId(), row.recordedAt());
        String parent = spanId(row.parentSpanId());
        if (parent.isEmpty()) {
            // Only a native span was stored without a parent. It hangs under its run, whose span id is the run's own id.
            parent = owner == null ? run : owner.spanId();
        }
        return new SpanWrite(row.projectId(), owner == null ? run : owner.traceId(),
                spanId(id(row.id(), row.projectId(), row.startTime(), row.duration(), row.name()).toString()), parent, row.name(),
                row.startTime(), row.duration(), SpanKind.SPAN_KIND_UNSPECIFIED_VALUE, StatusCode.STATUS_CODE_UNSET_VALUE,
                owner == null ? "" : owner.serverName(), "", withoutIdentity(row.attributes()), null, null);
    }

    /**
     * Stands in for the nil UUID, which the old ingest stored whenever a client sent it as a run or span id. The stand-in is
     * derived from the row, so it differs between rows and is the same on every read of one.
     */
    static UUID id(UUID id, UUID projectId, Instant time, long duration, String name) {
        if (id != null && !Uuids.isNil(id)) {
            return id;
        }
        long unixNanos = time.getEpochSecond() * 1_000_000_000L + time.getNano();
        return Uuid5.of(projectId, (unixNanos + "|" + duration + "|" + name).getBytes(StandardCharsets.UTF_8));
    }

    /** The trace an OTel row was sent with wins over the id the old browser correlation filed it under. */
    static String traceId(Map<String, String> attributes, String distributed, UUID id) {
        String sent = normalized(attributes == null ? "" : attributes.getOrDefault(TRACE_ID_ATTRIBUTE, ""));
        if (isTraceId(sent)) {
            return sent;
        }
        String filed = normalized(distributed);
        return isTraceId(filed) ? filed : hex(id);
    }

    /**
     * Undoes the old storage of an OTel span id, which was kept as a UUID with eight zero bytes in front. A native id is a real
     * UUID and stays 32 characters. An all-zero id is no id.
     */
    static String spanId(String stored) {
        String id = normalized(stored);
        if (id.length() == 32 && id.startsWith(PADDING)) {
            id = id.substring(16);
        }
        return id.chars().allMatch(c -> c == '0') ? "" : id;
    }

    static String hex(UUID id) {
        return normalized(id.toString());
    }

    private static String normalized(String id) {
        return id == null ? "" : id.trim().replace("-", "").toLowerCase(Locale.ROOT);
    }

    private static boolean isTraceId(String id) {
        return id.length() == 32 && !id.equals(PADDING + PADDING)
                && id.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f');
    }

    private static Map<String, String> withoutIdentity(Map<String, String> attributes) {
        if (attributes == null) {
            return Map.of();
        }
        Map<String, String> kept = new HashMap<>(attributes);
        kept.keySet().removeIf(key -> key.startsWith(IDENTITY_PREFIX));
        return kept;
    }
}
