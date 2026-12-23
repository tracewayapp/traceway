package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.SessionRecording;

import java.util.List;

public final class SqliteSessionRecordingRepository implements SessionRecordingRepository {
    @Override
    public void insert(List<SessionRecording> recordings) {
        SqliteInserts.insert("session_recordings",
                "id, project_id, exception_id, session_id, segment_index, file_path, recorded_at, ended_at", recordings,
                r -> new Object[] {r.id(), r.projectId(), r.exceptionId(), r.sessionId(), r.segmentIndex(), r.filePath(),
                    r.recordedAt(), r.endedAt()});
    }
}
