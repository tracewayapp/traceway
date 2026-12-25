package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import com.tracewayapp.traceway.repositories.telemetry.SessionRecordingRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseSessionRecordingRepository implements SessionRecordingRepository {
    private static final InsertStatement INSERT = InsertStatement.of("session_recordings",
            "id, project_id, exception_id, session_id, segment_index, file_path, recorded_at, ended_at",
            Partition.daily("recorded_at"));

    private final ClickHouseInserts clickHouseInserts;

    ClickHouseSessionRecordingRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
    }

    @Override
    public void insert(List<SessionRecording> recordings) {
        clickHouseInserts.insert(INSERT, recordings, r -> new Object[] {
            r.id(), r.projectId(), r.exceptionId(), r.sessionId(), r.segmentIndex(), r.filePath(), r.recordedAt(), r.endedAt(),
        });
    }
}
