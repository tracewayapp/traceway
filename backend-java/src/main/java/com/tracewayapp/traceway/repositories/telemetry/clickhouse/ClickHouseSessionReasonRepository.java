package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.models.telemetry.SessionReason;
import com.tracewayapp.traceway.repositories.telemetry.SessionReasonRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

/** Rows of the same session, trigger and revision are merged by the table engine, and readers take the earliest. */
@Repository
@ClickHouseStorage
public class ClickHouseSessionReasonRepository implements SessionReasonRepository {
    private static final InsertStatement INSERT = InsertStatement.of("session_recording_reasons",
            "project_id, session_id, trigger_id, revision, name, sequence, fired_at", null);

    private final ClickHouseInserts clickHouseInserts;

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
