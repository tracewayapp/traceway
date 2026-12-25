package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.RecordingReason;
import com.tracewayapp.traceway.models.telemetry.Session;
import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The reads over sessions, session_recordings and session_recording_reasons. */
public interface SessionReads {
    /** The key of a filter whose value is the comma-separated ids of triggers, any of which recorded the session. */
    String RECORDING_TRIGGER = "__recording_trigger";

    /** Sorted by start, or by {@code duration}. */
    Page<Session> list(Window window, String search, List<AttributeFilter> filters, Page.Request page, SortOrder order);

    /** @throws UnknownSuggestionException when sessions have no such field */
    List<String> suggest(Window window, String search, List<AttributeFilter> filters, FilterSuggestion wanted);

    /** Looks within a day of {@code startedAt}, or everywhere when it is null. */
    Optional<Session> find(UUID projectId, UUID id, Instant startedAt);

    /** The files of an exception's recording in the order they play; empty when it has none. */
    List<SessionRecording> recordingOfException(UUID projectId, UUID exceptionId);

    List<SessionRecording> recordingOfSession(UUID projectId, UUID sessionId, Instant startedAt);

    /** Why each session was recorded, one reason per revision of a trigger. */
    Map<UUID, List<RecordingReason>> reasons(UUID projectId, Collection<UUID> sessionIds);

    /** The reasons any session of the project was recorded for, the latest first. */
    List<RecordingReason> reasons(UUID projectId);
}
