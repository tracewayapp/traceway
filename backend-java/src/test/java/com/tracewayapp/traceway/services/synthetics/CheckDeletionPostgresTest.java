package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.app.bindings.MonitorRows;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.PostgresSchema;
import com.tracewayapp.traceway.models.oncall.Page;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Needs a database of its own: {@code TEST_POSTGRES_JDBC=jdbc:postgresql://host:port/name?stringtype=unspecified&amp;user=...}. */
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_JDBC", matches = ".+")
class CheckDeletionPostgresTest {
    private Db db;

    private int insert(String sql, Object... values) {
        return db.transaction(() -> db.main().jdbc().sql(sql + " RETURNING id").params(values).query(Integer.class).single());
    }

    @Test
    @Timeout(30)
    void waitsForAProbeThatIsAboutToResolveThePage() throws Exception {
        try (HikariDataSource pool = new HikariDataSource()) {
            pool.setJdbcUrl(System.getenv("TEST_POSTGRES_JDBC"));
            db = Db.of(Storage.PGCH, new Database("main", Dialect.POSTGRES, pool, Database.TimeText.NATIVE), null, null);
            PostgresSchema.migrate(db.main());
            Parts parts = Parts.of(db);
            SyntheticCheck check = new MonitorRows(parts).check(Instant.now());
            int organization = insert("INSERT INTO organizations (name) VALUES ('Shop')");
            int channel = insert("INSERT INTO notification_channels (project_id, name, channel_type) VALUES (?, 'Ops', 'escalation')", check.projectId());
            int rule = insert("INSERT INTO notification_rules (project_id, channel_id, name, rule_type) VALUES (?, ?, 'Down', 'check_down')",
                    check.projectId(), channel);
            int page = insert("INSERT INTO pages (organization_id, project_id, rule_id, dedup_key) VALUES (?, ?, ?, ?)", organization,
                    check.projectId(), rule, Page.dedupKey(rule, "check:" + check.id()));
            try (Connection probe = pool.getConnection(); Statement statement = probe.createStatement()) {
                probe.setAutoCommit(false);
                statement.execute("SELECT id FROM synthetic_checks WHERE id = " + check.id() + " FOR NO KEY UPDATE");
                CompletableFuture<Void> deletion = CompletableFuture.runAsync(
                        () -> parts.get(SyntheticCheckService.class).delete(check.projectId(), check.id()), r -> Thread.ofVirtual().start(r));
                while (db.transaction(() -> db.main().jdbc().sql("SELECT COUNT(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0")
                        .query(Integer.class).single()) == 0) {
                    Thread.sleep(5);
                }
                assertEquals(1, statement.executeUpdate("UPDATE pages SET status = 'resolved' WHERE id = " + page));
                probe.commit();
                deletion.get(10, TimeUnit.SECONDS);
            }
            assertEquals(0, db.transaction(() -> db.main().jdbc().sql("SELECT count(*) FROM synthetic_checks WHERE id = ?").params(check.id())
                    .query(Integer.class).single()));
        }
    }
}
