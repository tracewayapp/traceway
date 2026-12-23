package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.SessionReason;

import java.util.List;

public final class SqliteSessionReasonRepository implements SessionReasonRepository {
    @Override
    public void upsert(List<SessionReason> reasons) {
        SqliteInserts.run("""
                INSERT INTO session_recording_reasons (project_id, session_id, trigger_id, revision, name, sequence, fired_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (project_id, trigger_id, session_id, revision) DO UPDATE
                SET fired_at = MIN(excluded.fired_at, session_recording_reasons.fired_at)""", reasons,
                reason -> new Object[] {
                    reason.projectId(), reason.sessionId(), reason.triggerId(), reason.revision(), reason.name(),
                    reason.sequence(), reason.firedAt().toEpochMilli(),
                });
    }
}
