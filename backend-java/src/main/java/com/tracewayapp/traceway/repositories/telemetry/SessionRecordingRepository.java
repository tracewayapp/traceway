package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import java.util.List;

/** session_recordings. */
public interface SessionRecordingRepository {
    void insert(List<SessionRecording> recordings);
}
