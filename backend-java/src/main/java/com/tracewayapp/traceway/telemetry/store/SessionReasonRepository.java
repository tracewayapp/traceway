package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.SessionReason;

import java.util.List;

/** session_recording_reasons. */
public interface SessionReasonRepository {
    /** Keeps the earliest firing of each trigger revision in a session. */
    void upsert(List<SessionReason> reasons);
}
