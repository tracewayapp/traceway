package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import com.tracewayapp.traceway.repositories.telemetry.SessionRecordingRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
class EmbeddedSessionRecordingRepository implements SessionRecordingRepository {
    private static final TableRows<SessionRecording> SESSION_RECORDINGS = new TableRows<>("session_recordings",
            "id, project_id, exception_id, session_id, segment_index, file_path, recorded_at, ended_at", r -> new Object[] {
                r.id(), r.projectId(), r.exceptionId(), r.sessionId(), r.segmentIndex(), r.filePath(), r.recordedAt(),
                r.endedAt()});

    private final RowWriter writer;

    EmbeddedSessionRecordingRepository(RowWriter writer) {
        this.writer = writer;
    }

    /** A segment that is missing here leaves its file orphaned in storage, and the uploader counts failed batches. */
    @Override
    public void insert(List<SessionRecording> recordings) {
        writer.writeAll(SESSION_RECORDINGS, recordings);
    }
}
