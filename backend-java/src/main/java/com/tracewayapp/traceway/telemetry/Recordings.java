package com.tracewayapp.traceway.telemetry;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.telemetry.model.SessionRecording;
import com.tracewayapp.traceway.telemetry.read.SessionReads;
import com.tracewayapp.traceway.telemetry.read.TelemetryReadException;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * Session replays, put together from the segments the SDKs uploaded. The events, log lines and actions stay the text they
 * arrived as; only items that are objects are kept, since the player reads every item as one.
 */
@Singleton
final class Recordings {
    private final SessionReads sessionReads;
    private final ObjectStore objectStore;

    @Inject
    Recordings(SessionReads sessionReads, ObjectStore objectStore) {
        this.sessionReads = sessionReads;
        this.objectStore = objectStore;
    }

    /**
     * What the player gets.
     *
     * @param truncated the recording stops early, because it holds more than one read returns
     */
    record Recording(List<RawJson> events, @OmitEmpty List<RawJson> logs, @OmitEmpty List<RawJson> actions,
                     @OmitEmpty OffsetDateTime startedAt, @OmitEmpty OffsetDateTime endedAt, @OmitEmpty boolean truncated) {
        private boolean isEmpty() {
            return events.isEmpty() && logs.isEmpty() && actions.isEmpty();
        }
    }

    private record Stored(RawJson events, RawJson logs, RawJson actions, OffsetDateTime startedAt, OffsetDateTime endedAt) {}

    private record Segment(int size, Recording content) {}

    /** How much of a session one read returns. Past either cap the recording ends at a segment boundary. */
    record Limits(int segments, long bytes) {
        static final Limits DEFAULT = new Limits(2000, 64L << 20);
    }

    private static final int CONCURRENT_READS = 16;
    private static final String VIDEO = "flutter_video";

    /** The segments in their order, read a window at a time so that memory stays within the byte cap plus one window. */
    Recording of(List<SessionRecording> segments, Limits limits) {
        List<RawJson> events = new ArrayList<>();
        List<RawJson> logs = new ArrayList<>();
        List<RawJson> actions = new ArrayList<>();
        OffsetDateTime startedAt = null;
        OffsetDateTime endedAt = null;
        boolean truncated = segments.size() > limits.segments;
        List<SessionRecording> wanted = truncated ? segments.subList(0, limits.segments) : segments;
        long budget = limits.bytes;
        reading:
        for (int start = 0; start < wanted.size(); start += CONCURRENT_READS) {
            for (Segment segment : read(wanted.subList(start, Math.min(start + CONCURRENT_READS, wanted.size())))) {
                if (segment.size > budget) {
                    truncated = true;
                    break reading;
                }
                budget -= segment.size;
                Recording content = segment.content;
                events.addAll(orEmpty(content.events));
                logs.addAll(orEmpty(content.logs));
                actions.addAll(orEmpty(content.actions));
                if (content.startedAt != null && (startedAt == null || content.startedAt.isBefore(startedAt))) {
                    startedAt = content.startedAt;
                }
                if (content.endedAt != null && (endedAt == null || content.endedAt.isAfter(endedAt))) {
                    endedAt = content.endedAt;
                }
            }
        }
        return new Recording(events, logs, actions, startedAt, endedAt, truncated);
    }

    private static List<RawJson> orEmpty(List<RawJson> items) {
        return items == null ? List.of() : items;
    }

    /** The recording of an exception, null when it has none that can be read. */
    Recording ofException(UUID projectId, UUID exceptionId) {
        List<SessionRecording> segments;
        try {
            segments = sessionReads.recordingOfException(projectId, exceptionId);
        } catch (TelemetryReadException e) {
            Log.error("failed to load the session recording of exception " + exceptionId, e);
            return null;
        }
        if (segments.size() == 1) {
            return clip(segments.getFirst().filePath());
        }
        Recording recording = of(segments, Limits.DEFAULT);
        return recording.isEmpty() ? null : recording;
    }

    /** One stored file as it was uploaded. The oldest hold only the array of events. */
    private Recording clip(String key) {
        if (key.isEmpty()) {
            return null;
        }
        try {
            String text = new String(objectStore.read(key), StandardCharsets.UTF_8);
            return decode(text.stripLeading().startsWith("[") ? "{\"events\":" + text + "}" : text);
        } catch (IOException e) {
            Log.error("failed to read session recording (key=" + key + ")", e);
            return null;
        }
    }

    private static Recording decode(String text) throws IOException {
        Stored stored = GoJson.decode(text, Stored.class);
        if (stored == null) {
            return new Recording(null, null, null, null, null, false);
        }
        return new Recording(objects(stored.events), objects(stored.logs), objects(stored.actions), stored.startedAt, stored.endedAt,
                false);
    }

    /** Null for anything but an array. */
    private static List<RawJson> objects(RawJson array) {
        if (array == null || array.text().isEmpty()) {
            return null;
        }
        try {
            RawJson[] items = GoJson.decode(array.text(), RawJson[].class);
            return items == null ? null : Arrays.stream(items).filter(item -> item.text().startsWith("{")).toList();
        } catch (IOException e) {
            return null;
        }
    }

    /** The segments that could be read. */
    private List<Segment> read(List<SessionRecording> segments) {
        try (ExecutorService readers = Executors.newVirtualThreadPerTaskExecutor()) {
            return segments.stream().map(segment -> CompletableFuture.supplyAsync(() -> read(segment.filePath()), readers)).toList()
                    .stream().map(CompletableFuture::join).filter(Objects::nonNull).toList();
        }
    }

    private Segment read(String key) {
        try {
            byte[] file = objectStore.read(key);
            Recording content = decode(new String(file, StandardCharsets.UTF_8));
            return new Segment(file.length, new Recording(timed(content), content.logs, content.actions, content.startedAt,
                    content.endedAt, false));
        } catch (IOException e) {
            Log.error("failed to read session segment (key=" + key + ")", e);
            return null;
        }
    }

    /**
     * Gives video events the wall-clock span of their segment. The segments of a session become one list of events, and the
     * player needs to know where each clip sits on the session's clock. One that says when it started keeps its own.
     */
    private static List<RawJson> timed(Recording segment) {
        if (segment.startedAt == null || segment.events == null) {
            return segment.events;
        }
        String span = Stream.of(segment.endedAt == null ? null : "\"endedAt\":" + GoJson.encodeString(segment.endedAt.toInstant()),
                "\"startedAt\":" + GoJson.encodeString(segment.startedAt.toInstant())).filter(Objects::nonNull)
                .reduce((a, b) -> a + "," + b).orElseThrow();
        return segment.events.stream().map(event -> isUntimedVideo(event) ? stamp(event, span) : event).toList();
    }

    private static boolean isUntimedVideo(RawJson event) {
        // Events of web pages never name the type, so the full decode only runs for video clips.
        if (!event.text().contains("\"" + VIDEO + "\"")) {
            return false;
        }
        JsonNode node = RawJson.treeOrNull(event);
        return node != null && node.path("type").asText().equals(VIDEO) && !node.has("startedAt");
    }

    private static RawJson stamp(RawJson event, String span) {
        String rest = event.text().substring(1).stripLeading();
        return new RawJson("{" + span + (rest.startsWith("}") ? "" : ",") + rest);
    }
}
