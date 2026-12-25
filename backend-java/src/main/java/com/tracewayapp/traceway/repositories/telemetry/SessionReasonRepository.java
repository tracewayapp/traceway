package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.SessionReason;
import java.util.List;

/** session_recording_reasons. */
public interface SessionReasonRepository {
    /** Keeps the earliest firing of each trigger revision in a session. */
    void upsert(List<SessionReason> reasons);
}
