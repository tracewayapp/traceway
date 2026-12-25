package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.SessionReason;
import com.tracewayapp.traceway.repositories.telemetry.SessionReasonRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedSessionReasonRepository implements SessionReasonRepository {
    private static final String UPSERT = """
            INSERT INTO session_recording_reasons (project_id, session_id, trigger_id, revision, name, sequence, fired_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (project_id, trigger_id, session_id, revision) DO UPDATE
            SET fired_at = CASE WHEN excluded.fired_at < session_recording_reasons.fired_at THEN excluded.fired_at
                ELSE session_recording_reasons.fired_at END""";

    private final EmbeddedInserts embeddedInserts;

    EmbeddedSessionReasonRepository(EmbeddedInserts embeddedInserts) {
        this.embeddedInserts = embeddedInserts;
    }

    @Override
    public void upsert(List<SessionReason> reasons) {
        embeddedInserts.run(UPSERT, reasons, r -> new Object[] {
                r.projectId(), r.sessionId(), r.triggerId(), r.revision(), r.name(), r.sequence(),
                r.firedAt().toEpochMilli()});
    }
}
