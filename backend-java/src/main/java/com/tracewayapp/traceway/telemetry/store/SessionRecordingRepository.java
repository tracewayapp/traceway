package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.SessionRecording;

import java.util.List;

/** session_recordings. */
public interface SessionRecordingRepository {
    static SessionRecordingRepository get() {
        return Repositories.get(SessionRecordingRepository.class);
    }

    void insert(List<SessionRecording> recordings);
}
