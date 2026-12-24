package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.telemetry.model.SessionReason;

import java.util.List;

/** Rows of the same session, trigger and revision are merged by the table engine, and readers take the earliest. */
public final class ClickHouseSessionReasonRepository implements SessionReasonRepository {
    private static final InsertStatement INSERT = InsertStatement.of("session_recording_reasons",
            "project_id, session_id, trigger_id, revision, name, sequence, fired_at", null);

    @Override
    public void upsert(List<SessionReason> reasons) {
        ClickHouseInserts.insert(INSERT, reasons, r -> new Object[] {
            r.projectId(), r.sessionId(), r.triggerId(), r.revision(), r.name(), r.sequence(), r.firedAt().toEpochMilli(),
        });
    }
}
