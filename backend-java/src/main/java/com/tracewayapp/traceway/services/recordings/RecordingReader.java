package com.tracewayapp.traceway.services.recordings;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.telemetry.RecordingResponse;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import com.tracewayapp.traceway.repositories.telemetry.SessionReads;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import com.tracewayapp.traceway.storage.ObjectStore;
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
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Session replays, put together from the segments the SDKs uploaded. The events, log lines and actions stay the text they
 * arrived as; only items that are objects are kept, since the player reads every item as one.
 */
@Service
public class RecordingReader {
    private static final int CONCURRENT_READS = 16;
    private static final String VIDEO = "flutter_video";

    private final SessionReads sessionReads;
    private final ObjectStore objectStore;

    RecordingReader(SessionReads sessionReads, ObjectStore objectStore) {
        this.sessionReads = sessionReads;
        this.objectStore = objectStore;
    }

    private record Stored(RawJson events, RawJson logs, RawJson actions, OffsetDateTime startedAt, OffsetDateTime endedAt) {}

    private record Segment(int size, RecordingResponse content) {}

    /** How much of a session one read returns. Past either cap the recording ends at a segment boundary. */
    public record Limits(int segments, long bytes) {
        public static final Limits DEFAULT = new Limits(2000, 64L << 20);
    }

    /** The segments in their order, read a window at a time so that memory stays within the byte cap plus one window. */
    public RecordingResponse of(List<SessionRecording> segments, Limits limits) {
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
                RecordingResponse content = segment.content();
                events.addAll(orEmpty(content.events()));
                logs.addAll(orEmpty(content.logs()));
                actions.addAll(orEmpty(content.actions()));
                if (content.startedAt() != null && (startedAt == null || content.startedAt().isBefore(startedAt))) {
                    startedAt = content.startedAt();
                }
                if (content.endedAt() != null && (endedAt == null || content.endedAt().isAfter(endedAt))) {
                    endedAt = content.endedAt();
                }
            }
        }
        return new RecordingResponse(events, logs, actions, startedAt, endedAt, truncated);
    }

    private static List<RawJson> orEmpty(@Nullable List<RawJson> items) {
        return items == null ? List.of() : items;
    }

    /** The recording of an exception, null when it has none that can be read. */
    public @Nullable RecordingResponse ofException(UUID projectId, UUID exceptionId) {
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
        RecordingResponse recording = of(segments, Limits.DEFAULT);
        return isEmpty(recording) ? null : recording;
    }

    private static boolean isEmpty(RecordingResponse recording) {
        return recording.events().isEmpty() && recording.logs().isEmpty() && recording.actions().isEmpty();
    }

    /** One stored file as it was uploaded. The oldest hold only the array of events. */
    private @Nullable RecordingResponse clip(String key) {
        if (key.isEmpty()) {
            return null;
        }
        try {
            String text = new String(objectStore.read(key), StandardCharsets.UTF_8);
            return decode(text.stripLeading().startsWith("[") ? "{\"events\":" + text + "}" : text);
        } catch (IOException | JacksonException e) {
            Log.error("failed to read session recording (key=" + key + ")", e);
            return null;
        }
    }

    private static RecordingResponse decode(String text) {
        Stored stored = Json.decode(text, Stored.class);
        if (stored == null) {
            return new RecordingResponse(null, null, null, null, null, false);
        }
        return new RecordingResponse(objects(stored.events), objects(stored.logs), objects(stored.actions), stored.startedAt,
                stored.endedAt, false);
    }

    /** Null for anything but an array. */
    private static @Nullable List<RawJson> objects(@Nullable RawJson array) {
        if (array == null || array.text().isEmpty()) {
            return null;
        }
        try {
            RawJson[] items = Json.decode(array.text(), RawJson[].class);
            return items == null ? null : Arrays.stream(items).filter(item -> item.text().startsWith("{")).toList();
        } catch (JacksonException e) {
            return null;
        }
    }

    /** The segments that could be read. */
    private List<Segment> read(List<SessionRecording> segments) {
        try (ExecutorService readers = Executors.newVirtualThreadPerTaskExecutor()) {
            return segments.stream()
                    .map(segment -> CompletableFuture.supplyAsync(() -> read(segment.filePath()), readers)).toList()
                    .stream().map(CompletableFuture::join).filter(Objects::nonNull).toList();
        }
    }

    private @Nullable Segment read(String key) {
        try {
            byte[] file = objectStore.read(key);
            RecordingResponse content = decode(new String(file, StandardCharsets.UTF_8));
            return new Segment(file.length, new RecordingResponse(timed(content), content.logs(), content.actions(),
                    content.startedAt(), content.endedAt(), false));
        } catch (IOException | JacksonException e) {
            Log.error("failed to read session segment (key=" + key + ")", e);
            return null;
        }
    }

    /**
     * Gives video events the wall-clock span of their segment. The segments of a session become one list of events, and the
     * player needs to know where each clip sits on the session's clock. One that says when it started keeps its own.
     */
    private static @Nullable List<RawJson> timed(RecordingResponse segment) {
        if (segment.startedAt() == null || segment.events() == null) {
            return segment.events();
        }
        String start = "\"startedAt\":" + Json.encodeString(segment.startedAt().toInstant());
        String span = segment.endedAt() == null ? start
                : "\"endedAt\":" + Json.encodeString(segment.endedAt().toInstant()) + "," + start;
        return segment.events().stream().map(event -> isUntimedVideo(event) ? stamp(event, span) : event).toList();
    }

    private static boolean isUntimedVideo(RawJson event) {
        // Events of web pages never name the type, so the full decode only runs for video clips.
        if (!event.text().contains("\"" + VIDEO + "\"")) {
            return false;
        }
        JsonNode node = RawJson.treeOrNull(event);
        return node != null && node.path("type").asString("").equals(VIDEO) && !node.has("startedAt");
    }

    private static RawJson stamp(RawJson event, String span) {
        String rest = event.text().substring(1).stripLeading();
        return new RawJson("{" + span + (rest.startsWith("}") ? "" : ",") + rest);
    }
}
