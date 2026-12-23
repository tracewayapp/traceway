package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.telemetry.model.SessionRecording;

import java.util.List;

public final class ClickHouseSessionRecordingRepository implements SessionRecordingRepository {
    private static final InsertStatement INSERT = InsertStatement.of("session_recordings",
            "id, project_id, exception_id, session_id, segment_index, file_path, recorded_at, ended_at",
            Partition.daily("recorded_at"));

    @Override
    public void insert(List<SessionRecording> recordings) {
        ClickHouseInserts.insert(INSERT, recordings, r -> new Object[] {
            r.id(), r.projectId(), r.exceptionId(), r.sessionId(), r.segmentIndex(), r.filePath(), r.recordedAt(), r.endedAt(),
        });
    }
}
