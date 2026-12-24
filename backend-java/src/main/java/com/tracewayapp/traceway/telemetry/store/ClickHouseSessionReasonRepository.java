package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.telemetry.model.SessionReason;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.List;

/** Rows of the same session, trigger and revision are merged by the table engine, and readers take the earliest. */
@Singleton
public final class ClickHouseSessionReasonRepository implements SessionReasonRepository {
    private static final InsertStatement INSERT = InsertStatement.of("session_recording_reasons",
            "project_id, session_id, trigger_id, revision, name, sequence, fired_at", null);

    private final ClickHouseInserts clickHouseInserts;

    @Inject
    ClickHouseSessionReasonRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
    }

    @Override
    public void upsert(List<SessionReason> reasons) {
        clickHouseInserts.insert(INSERT, reasons, r -> new Object[] {
            r.projectId(), r.sessionId(), r.triggerId(), r.revision(), r.name(), r.sequence(), r.firedAt().toEpochMilli(),
        });
    }
}
