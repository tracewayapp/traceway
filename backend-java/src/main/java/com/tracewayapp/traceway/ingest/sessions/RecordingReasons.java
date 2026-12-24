package com.tracewayapp.traceway.ingest.sessions;

import com.tracewayapp.traceway.telemetry.model.LogRecord;
import com.tracewayapp.traceway.telemetry.model.SessionReason;
import com.tracewayapp.traceway.telemetry.store.AttributeText;
import com.tracewayapp.traceway.telemetry.store.SessionReasonRepository;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Notes why a session was recorded, from the event a remote config trigger emits when it fires. It is the client's own
 * account, not proof that a replay arrived, and keeps the trigger's steps as they were then.
 */
@Singleton
public final class RecordingReasons {
    private static final int MAX_STEPS_BYTES = 16384;
    private static final int MAX_NAME_LENGTH = 128;
    private static final Duration MAX_AGE = Duration.ofHours(72);
    private static final Duration MAX_AHEAD = Duration.ofMinutes(5);

    private final SessionReasonRepository sessionReasonRepository;
    private final RecordingReasons.StepReader stepReader;

    @Inject
    RecordingReasons(SessionReasonRepository sessionReasonRepository, RecordingReasons.StepReader stepReader) {
        this.sessionReasonRepository = sessionReasonRepository;
        this.stepReader = stepReader;
    }

    /** The steps of a trigger: their JSON as the server writes it, and a label for each. */
    public record Steps(String canonicalJson, List<String> labels) {}

    /** Reads the steps a client reports. The rules of a valid trigger belong to remote SDK config. */
    public interface StepReader {
        /** Null for steps no valid trigger with this id could have. */
        Steps read(String triggerId, String stepsJson);
    }

    public void store(List<LogRecord> records) {
        List<SessionReason> reasons = new ArrayList<>();
        Instant now = Instant.now();
        for (LogRecord record : records) {
            SessionReason reason = read(record, now);
            if (reason != null) {
                reasons.add(reason);
            }
        }
        if (!reasons.isEmpty()) {
            sessionReasonRepository.upsert(reasons);
        }
    }

    private SessionReason read(LogRecord record, Instant now) {
        Map<String, String> attributes = record.logAttributes();
        if (!"traceway.trigger.fired".equals(attributes.get("event.name")) || !"true".equals(attributes.get("traceway.trigger.replay"))) {
            return null;
        }
        UUID sessionId = sessionId(record);
        String json = attributes.getOrDefault("traceway.trigger.steps", "");
        if (sessionId == null || GoStrings.utf8Length(json) > MAX_STEPS_BYTES || record.timestamp().isBefore(now.minus(MAX_AGE))
                || record.timestamp().isAfter(now.plus(MAX_AHEAD))) {
            return null;
        }
        String triggerId = attributes.getOrDefault("traceway.trigger.id", "");
        Steps steps = stepReader.read(triggerId, json);
        if (steps == null) {
            return null;
        }
        String name = attributes.getOrDefault("traceway.trigger.name", "");
        return new SessionReason(record.projectId(), sessionId, triggerId, revision(name, steps), name.isEmpty() ? triggerId : shortened(name),
                String.join(" → ", steps.labels()), record.timestamp());
    }

    private static UUID sessionId(LogRecord record) {
        String text = record.logAttributes().getOrDefault(AttributeText.SESSION_ID, "");
        if (text.isEmpty() && record.resourceAttributes() != null) {
            text = record.resourceAttributes().getOrDefault(AttributeText.SESSION_ID, "");
        }
        UUID id = Uuids.parse(text);
        return id == null || Uuids.isNil(id) ? null : id;
    }

    private static String shortened(String name) {
        return name.codePointCount(0, name.length()) <= MAX_NAME_LENGTH ? name
                : name.substring(0, name.offsetByCodePoints(0, MAX_NAME_LENGTH));
    }

    private static String revision(String name, Steps steps) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((name + "\0" + steps.canonicalJson()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
