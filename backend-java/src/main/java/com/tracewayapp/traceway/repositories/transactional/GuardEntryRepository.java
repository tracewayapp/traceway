package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.models.clientmetrics.GuardEntry;
import com.tracewayapp.traceway.util.Uuids;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** client_metric_guard_entries: what the client metrics guard has admitted, shared by the backend instances. */
@Repository
public class GuardEntryRepository {
    private final JdbcClient jdbc;
    private final Db db;

    GuardEntryRepository(JdbcClient jdbc, Db db) {
        this.jdbc = jdbc;
        this.db = db;
    }

    /** An entry another instance already wrote is left as it is. */
    public void insert(List<GuardEntry> entries, Instant now) {
        for (GuardEntry entry : entries) {
            jdbc.sql("""
                            INSERT INTO client_metric_guard_entries (project_id, day, scope, value, created_at)
                            VALUES (:project_id, :day, :scope, :value, :created_at)
                            ON CONFLICT (project_id, day, scope, value) DO NOTHING""")
                    .param("project_id", entry.projectId().toString())
                    .param("day", entry.day())
                    .param("scope", entry.scope())
                    .param("value", entry.value())
                    .param("created_at", time(now))
                    .update();
        }
    }

    /** The entries of a day and the registrations (day 0) created after {@code since}. */
    public List<GuardEntry> findSince(long day, Instant since) {
        return jdbc.sql("""
                        SELECT project_id, day, scope, value FROM client_metric_guard_entries
                        WHERE day IN (0, :day) AND created_at > :since""")
                .param("day", day)
                .param("since", time(since))
                .query((row, context) -> new GuardEntry(Uuids.parse(row.getString("project_id")), row.getLong("day"),
                        row.getString("scope"), row.getString("value")))
                .list().stream()
                .filter(entry -> entry.projectId() != null)
                .toList();
    }

    /** Deletes the daily entries of earlier days. Registrations stay. */
    public void pruneBefore(long day) {
        jdbc.sql("DELETE FROM client_metric_guard_entries WHERE day > 0 AND day < :day").param("day", day).update();
    }

    /** SQLite compares times as text, so they need a fixed width; PostgreSQL has a type for them. */
    private Object time(Instant instant) {
        return db.isSqlite() ? SqlTimes.fixedNano(instant) : instant;
    }
}
