package com.tracewayapp.traceway.ingest.report;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.tracewayapp.traceway.http.binding.GoType;
import com.tracewayapp.traceway.ingest.recordings.Segment;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * The body of {@code POST /api/report}, the protocol the Traceway SDKs spoke before OpenTelemetry. Whatever a sender leaves
 * out is empty here, and a missing time is the year 1. Durations are in nanoseconds.
 */
@GoType("clientcontrollers.ReportRequest")
record ReportRequest(
        @GoType("[]*clientmodels.CollectionFrame") List<Frame> collectionFrames,
        String appVersion,
        String serverName,
        String proguardUuid) {
    static final Instant NO_TIME = Instant.parse("0001-01-01T00:00:00Z");

    ReportRequest {
        collectionFrames = orEmpty(collectionFrames);
        appVersion = orEmpty(appVersion);
        serverName = orEmpty(serverName);
        proguardUuid = orEmpty(proguardUuid);
    }

    ReportRequest withFrames(List<Frame> frames) {
        return new ReportRequest(frames, appVersion, serverName, proguardUuid);
    }

    /** What is wrong with the batch as a whole, or null. */
    String problem() {
        for (Frame frame : collectionFrames) {
            if (frame == null) {
                return "collection frame must not be null";
            }
            if (frame.stackTraces().stream().anyMatch(Objects::isNull)) {
                return "exception must not be null";
            }
            if (frame.sessions().stream().anyMatch(Objects::isNull)) {
                return "session must not be null";
            }
        }
        return null;
    }

    @GoType("clientmodels.CollectionFrame")
    record Frame(
            @GoType("[]*clientmodels.ClientExceptionStackTrace") List<StackTrace> stackTraces,
            @GoType("[]*clientmodels.ClientMetricRecord") List<Metric> metrics,
            @GoType("[]*clientmodels.ClientTrace") List<Run> traces,
            @GoType("[]*clientmodels.ClientSessionRecording") List<Segment> sessionRecordings,
            @GoType("[]*clientmodels.ClientSession") List<Session> sessions) {
        Frame {
            stackTraces = orEmpty(stackTraces);
            metrics = orEmpty(metrics);
            traces = orEmpty(traces);
            sessionRecordings = orEmpty(sessionRecordings);
            sessions = orEmpty(sessions);
        }

        Frame withStackTraces(List<StackTrace> kept) {
            return new Frame(kept, metrics, traces, sessionRecordings, sessions);
        }
    }

    @GoType("clientmodels.ClientExceptionStackTrace")
    record StackTrace(
            String traceId,
            boolean isTask,
            String stackTrace,
            Instant recordedAt,
            @JsonSetter(contentNulls = Nulls.AS_EMPTY) Map<String, String> attributes,
            boolean isMessage,
            String sessionRecordingId,
            String sessionId,
            @JsonSetter(contentNulls = Nulls.AS_EMPTY) Map<String, String> debugIds) {
        StackTrace {
            traceId = orEmpty(traceId);
            stackTrace = orEmpty(stackTrace);
            recordedAt = orEmpty(recordedAt);
            attributes = orEmpty(attributes);
            sessionRecordingId = orEmpty(sessionRecordingId);
            sessionId = orEmpty(sessionId);
        }
    }

    @GoType("clientmodels.ClientMetricRecord")
    record Metric(String name, double value, Instant recordedAt, @JsonSetter(contentNulls = Nulls.AS_EMPTY) Map<String, String> tags) {
        Metric {
            name = orEmpty(name);
            recordedAt = orEmpty(recordedAt);
            tags = orEmpty(tags);
        }
    }

    /** One endpoint request or task run; the protocol calls it a trace. */
    @GoType("clientmodels.ClientTrace")
    record Run(
            String id,
            String endpoint,
            @GoType("time.Duration") long duration,
            Instant recordedAt,
            @GoType("int") long statusCode,
            @GoType("int") long bodySize,
            String clientIP,
            @JsonSetter(contentNulls = Nulls.AS_EMPTY) Map<String, String> attributes,
            @GoType("[]*clientmodels.ClientSpan") List<Child> spans,
            boolean isTask) {
        Run {
            id = orEmpty(id);
            endpoint = orEmpty(endpoint);
            recordedAt = orEmpty(recordedAt);
            clientIP = orEmpty(clientIP);
            attributes = orEmpty(attributes);
            spans = orEmpty(spans);
        }

        Stream<Child> children() {
            return spans.stream().filter(Objects::nonNull);
        }
    }

    @GoType("clientmodels.ClientSpan")
    record Child(String parentSpanId, @JsonSetter(contentNulls = Nulls.AS_EMPTY) Map<String, String> attributes, String id, String name,
            Instant startTime, @GoType("time.Duration") long duration) {
        Child {
            parentSpanId = orEmpty(parentSpanId);
            attributes = orEmpty(attributes);
            id = orEmpty(id);
            name = orEmpty(name);
            startTime = orEmpty(startTime);
        }
    }

    @GoType("clientmodels.ClientSession")
    record Session(String id, Instant startedAt, Instant endedAt, String clientIP,
            @JsonSetter(contentNulls = Nulls.AS_EMPTY) Map<String, String> attributes) {
        Session {
            id = orEmpty(id);
            startedAt = orEmpty(startedAt);
            clientIP = orEmpty(clientIP);
            attributes = orEmpty(attributes);
        }
    }

    private static String orEmpty(String text) {
        return text == null ? "" : text;
    }

    private static Instant orEmpty(Instant time) {
        return time == null ? NO_TIME : time;
    }

    private static <T> List<T> orEmpty(List<T> items) {
        return items == null ? List.of() : items;
    }

    private static Map<String, String> orEmpty(Map<String, String> entries) {
        return entries == null ? Map.of() : entries;
    }
}
