package com.tracewayapp.traceway.ingest.client;

import com.tracewayapp.traceway.clientmetrics.GuardEntry;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.PreparedBatch;

import java.time.Instant;
import java.util.List;

@Singleton
public final class SqlGuardEntryRepository implements GuardEntryRepository {
    private final Db db;

    @Inject
    SqlGuardEntryRepository(Db db) {
        this.db = db;
    }

    @Override
    public void insert(Handle tx, List<GuardEntry> entries, Instant now) {
        if (entries.isEmpty()) {
            return;
        }
        PreparedBatch batch = tx.prepareBatch("""
                INSERT INTO client_metric_guard_entries (project_id, day, scope, value, created_at)
                VALUES (:project_id, :day, :scope, :value, :created_at)
                ON CONFLICT (project_id, day, scope, value) DO NOTHING""");
        for (GuardEntry entry : entries) {
            batch.bind("project_id", entry.projectId().toString())
                    .bind("day", entry.day())
                    .bind("scope", entry.scope())
                    .bind("value", entry.value())
                    .bind("created_at", time(now))
                    .add();
        }
        batch.execute();
    }

    @Override
    public List<GuardEntry> findSince(Handle tx, long day, Instant since) {
        return tx.createQuery("""
                        SELECT project_id, day, scope, value FROM client_metric_guard_entries
                        WHERE day IN (0, :day) AND created_at > :since""")
                .bind("day", day)
                .bind("since", time(since))
                .map((row, context) -> new GuardEntry(Uuids.parse(row.getString("project_id")), row.getLong("day"),
                        row.getString("scope"), row.getString("value")))
                .filter(entry -> entry.projectId() != null)
                .list();
    }

    @Override
    public void pruneBefore(Handle tx, long day) {
        tx.createUpdate("DELETE FROM client_metric_guard_entries WHERE day > 0 AND day < :day").bind("day", day).execute();
    }

    /** SQLite compares times as text, so they need a fixed width; PostgreSQL has a type for them. */
    private Object time(Instant instant) {
        return db.isSqlite() ? SqlTimes.fixedNano(instant) : instant;
    }
}
