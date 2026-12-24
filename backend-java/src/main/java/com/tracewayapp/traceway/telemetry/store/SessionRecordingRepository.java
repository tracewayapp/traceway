package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.SessionRecording;

import java.util.List;

/** session_recordings. */
public interface SessionRecordingRepository {
    void insert(List<SessionRecording> recordings);
}
