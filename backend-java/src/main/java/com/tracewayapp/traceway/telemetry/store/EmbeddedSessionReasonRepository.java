package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.SessionReason;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.List;

@Singleton
final class EmbeddedSessionReasonRepository implements SessionReasonRepository {
    private static final String UPSERT = """
            INSERT INTO session_recording_reasons (project_id, session_id, trigger_id, revision, name, sequence, fired_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (project_id, trigger_id, session_id, revision) DO UPDATE
            SET fired_at = CASE WHEN excluded.fired_at < session_recording_reasons.fired_at THEN excluded.fired_at
                ELSE session_recording_reasons.fired_at END""";

    private final EmbeddedInserts embeddedInserts;

    @Inject
    EmbeddedSessionReasonRepository(EmbeddedInserts embeddedInserts) {
        this.embeddedInserts = embeddedInserts;
    }

    @Override
    public void upsert(List<SessionReason> reasons) {
        embeddedInserts.run(UPSERT, reasons, r -> new Object[] {
            r.projectId(), r.sessionId(), r.triggerId(), r.revision(), r.name(), r.sequence(), r.firedAt().toEpochMilli()});
    }
}
