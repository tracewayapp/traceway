package com.tracewayapp.traceway.services.recordings;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.tracewayapp.traceway.dto.ingest.RecordingSegment;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import com.tracewayapp.traceway.services.ingest.SourceMapped;
import com.tracewayapp.traceway.symbolicator.JsStack;
import com.tracewayapp.traceway.symbolicator.Symbolicator;
import com.tracewayapp.traceway.util.Uuids;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

/** A replay segment to write to the object store, and its row in session_recordings. */
public record RecordingJob(SessionRecording row, byte[] body) {
    private static final Set<String> NO_CONTENT = Set.of("", "null", "[]", "{}");

    /** The stored file. */
    @JsonPropertyOrder({"exceptionId", "sessionId", "segmentIndex", "events", "logs", "actions", "startedAt", "endedAt"})
    private record Stored(
            String exceptionId,
            @OmitEmpty String sessionId,
            @OmitEmpty int segmentIndex,
            RawJson events,
            @OmitEmpty RawJson logs,
            @OmitEmpty RawJson actions,
            @OmitEmpty OffsetDateTime startedAt,
            @OmitEmpty OffsetDateTime endedAt) {}

    /**
     * Empty for a segment without contents, or one that belongs to neither an exception nor a session and so could never be
     * found again.
     *
     * @param exceptionId the stored exception the segment shows, or null
     */
    public static Optional<RecordingJob> of(Symbolicator symbolicator, Project project, RecordingSegment sent, UUID exceptionId,
            Map<String, String> debugIds) {
        UUID sessionId = Uuids.parse(sent.sessionId());
        if (sessionId == null && (exceptionId == null || Uuids.isNil(exceptionId))) {
            return Optional.empty();
        }
        RecordingSegment segment = sent.withContents(objectsOf(sent.events()), objectsOf(sent.logs()), objectsOf(sent.actions()));
        if (isEmpty(segment.events()) && isEmpty(segment.logs()) && isEmpty(segment.actions())) {
            return Optional.empty();
        }
        RawJson logs = SourceMapped.isJavaScript(project) && !isEmpty(segment.logs())
                ? symbolicated(symbolicator, project, segment.logs(), debugIds) : segment.logs();
        byte[] body = Json.encode(new Stored(segment.exceptionId(), segment.sessionId(), segment.segmentIndex(), segment.events(),
                logs, segment.actions(), segment.startedAt(), segment.endedAt()));
        String key = sessionId == null ? "recordings/" + project.id() + "/" + exceptionId + ".json"
                : "recordings/" + project.id() + "/sessions/" + sessionId + "/" + segment.segmentIndex() + ".json";
        SessionRecording row = new SessionRecording(Uuids.random(), project.id(), exceptionId == null ? Uuids.NIL : exceptionId,
                sessionId, segment.segmentIndex(), key, Instant.now(),
                segment.endedAt() == null ? null : segment.endedAt().toInstant());
        return Optional.of(new RecordingJob(row, body));
    }

    /** The objects of an array: the player reads every entry as one. Null for anything but an array. */
    private static RawJson objectsOf(RawJson raw) {
        if (raw == null || raw.text().isEmpty() || raw.text().equals("null")) {
            return raw;
        }
        List<RawJson> items;
        try {
            items = Json.decode(raw.bytes(), new TypeReference<List<RawJson>>() {});
        } catch (JacksonException e) {
            return null;
        }
        List<RawJson> objects = items.stream().filter(item -> item != null && item.text().startsWith("{")).toList();
        return objects.size() == items.size() ? raw : RawJson.of(objects);
    }

    private static boolean isEmpty(RawJson raw) {
        return raw == null || NO_CONTENT.contains(raw.text().strip());
    }

    /** Resolves the stack traces that console.error lines print, the way the issue of the same error is resolved. */
    private static RawJson symbolicated(Symbolicator symbolicator, Project project, RawJson raw, Map<String, String> debugIds) {
        List<Map<String, RawJson>> logs;
        try {
            logs = Json.decode(raw.text().getBytes(StandardCharsets.UTF_8), new TypeReference<List<Map<String, RawJson>>>() {});
        } catch (JacksonException e) {
            return raw;
        }
        boolean changed = false;
        for (Map<String, RawJson> entry : logs) {
            if (!"error".equalsIgnoreCase(text(entry.get("level")))) {
                continue;
            }
            String message = text(entry.get("message"));
            String canonical = message == null ? null : JsStack.converted(message).orElse(null);
            if (canonical == null) {
                continue;
            }
            String resolved = symbolicator.resolveJs(project, canonical, debugIds);
            if (!resolved.equals(canonical)) {
                entry.put("message", RawJson.of(resolved));
                changed = true;
            }
        }
        return changed ? RawJson.of(logs) : raw;
    }

    private static String text(RawJson value) {
        JsonNode node = RawJson.treeOrNull(value);
        return node != null && node.isString() ? node.stringValue(null) : null;
    }
}
