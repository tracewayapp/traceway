package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.SessionRecording;
import com.tracewayapp.traceway.telemetry.model.SessionRecordingReason;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The reads over sessions, session_recordings and session_recording_reasons. */
public interface SessionReads {
    static SessionReads get() {
        return Repositories.get(SessionReads.class);
    }

    /** The key of a filter whose value is the comma-separated ids of triggers, any of which recorded the session. */
    String RECORDING_TRIGGER = "__recording_trigger";

    /** Sorted by start, or by {@code duration}. */
    Page<Session> list(Window window, String search, List<AttributeFilter> filters, Page.Request page, SortOrder order);

    /** Looks within a day of {@code startedAt}, or everywhere when it is null. */
    Optional<Session> find(UUID projectId, UUID id, Instant startedAt);

    /** The files of an exception's recording in the order they play; empty when it has none. */
    List<SessionRecording> recordingOfException(UUID projectId, UUID exceptionId);

    List<SessionRecording> recordingOfSession(UUID projectId, UUID sessionId, Instant startedAt);

    /** Why each session was recorded, one reason per revision of a trigger. */
    Map<UUID, List<SessionRecordingReason>> reasons(UUID projectId, Collection<UUID> sessionIds);

    /** The reasons any session of the project was recorded for, the latest first. */
    List<SessionRecordingReason> reasons(UUID projectId);
}
