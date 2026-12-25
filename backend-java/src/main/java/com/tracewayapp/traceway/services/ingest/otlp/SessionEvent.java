package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.SessionUpsert;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecordOrBuilder;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

/** Turns a session lifecycle event into a session upsert. */
final class SessionEvent {
    private static final String STARTED_AT = "traceway.session.started_at";
    private static final String STEERING_PREFIX = "traceway.session.";
    /** Traceway's own SDKs. The session page shows their version, which tells whether a client applies remote settings. */
    private static final Set<String> SDK_SCOPES = Set.of("@tracewayapp/frontend", "traceway-flutter", "traceway-ios",
            "traceway-android", "@tracewayapp/react-native");
    /**
     * How far a session's start may lie from an event of it, on the device's own clock. Sessions last about an hour; a start
     * outside is a unit slip in an SDK, such as microseconds sent as milliseconds.
     */
    private static final Duration MAX_BEFORE_EVENT = Duration.ofHours(24);
    private static final Duration MAX_AFTER_EVENT = Duration.ofMinutes(5);

    private SessionEvent() {}

    /**
     * Null when the event does not say which session it belongs to or when that began. ClickHouse sorts sessions by their
     * start, so an update with a different start would create a second session instead of replacing the first; only
     * session.start may do without one.
     */
    static SessionUpsert read(String event, Source source, LogRecordOrBuilder sent, LogRecord record,
            String clientIp, Instant ingestedAt) {
        UUID id = ExceptionAttributes.sessionId(sent.getAttributesList(), source.resource());
        if (id == null) {
            return null;
        }
        Instant eventTime = LogConverter.storedTime(sent, ingestedAt);
        Instant startedAt = startedAt(sent.getAttributesList(), eventTime);
        if (startedAt == null) {
            if (!event.equals(Events.SESSION_START)) {
                return null;
            }
            startedAt = eventTime;
        }
        Instant endedAt = event.equals(Events.SESSION_END) ? eventTime : null;
        long duration = endedAt == null ? 0 : Math.max(Duration.between(startedAt, endedAt).toNanos(), 0);
        return new SessionUpsert(id, record.projectId(), startedAt, endedAt, duration, clientIp,
                attributes(source, record, clientIp), source.appVersion(), source.serviceName(), "");
    }

    private static Map<String, String> attributes(Source source, LogRecord record, String clientIp) {
        Map<String, String> attributes = ExceptionAttributes.clientResource(source.resource());
        attributes.putAll(record.logAttributes());
        attributes.keySet().removeIf(key -> key.startsWith(STEERING_PREFIX) || key.equals(AttributeText.SESSION_ID)
                || key.equals(Events.NAME));
        if (!clientIp.isEmpty()) {
            attributes.put("client.ip", clientIp);
        }
        if (SDK_SCOPES.contains(record.scopeName()) && !record.scopeVersion().isEmpty()) {
            attributes.put("traceway.sdk.name", record.scopeName());
            attributes.put("traceway.sdk.version", record.scopeVersion());
        }
        return attributes;
    }

    private static Instant startedAt(List<KeyValue> attributes, Instant eventTime) {
        Instant startedAt = sentStart(attributes);
        boolean plausible = startedAt != null && !startedAt.isBefore(eventTime.minus(MAX_BEFORE_EVENT))
                && !startedAt.isAfter(eventTime.plus(MAX_AFTER_EVENT));
        return plausible ? startedAt : null;
    }

    private static Instant sentStart(List<KeyValue> attributes) {
        OptionalLong number = Attributes.integer(attributes, STARTED_AT);
        if (number.isPresent() && number.getAsLong() > 0) {
            return Instant.ofEpochMilli(number.getAsLong());
        }
        String text = Attributes.string(attributes, STARTED_AT);
        if (text.isEmpty()) {
            return null;
        }
        try {
            long millis = Long.parseLong(text);
            return millis > 0 ? Instant.ofEpochMilli(millis) : null;
        } catch (NumberFormatException notMillis) {
            try {
                return Json.parseTime(text).toInstant();
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    /** One upsert per session within a request: the latest snapshot wins and an end, once seen, stays. */
    static SessionUpsert latest(SessionUpsert previous, SessionUpsert next) {
        if (next.endedAt() != null || previous.endedAt() == null) {
            return next;
        }
        return new SessionUpsert(next.id(), next.projectId(), next.startedAt(), previous.endedAt(), previous.duration(),
                next.clientIP(), next.attributes(), next.appVersion(), next.serverName(), next.traceId());
    }
}
