package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.app.bindings.MonitorRows;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.PostgresSchema;
import com.tracewayapp.traceway.models.synthetics.CheckRun;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.repositories.transactional.CheckRunRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Needs an empty database: {@code TEST_POSTGRES_JDBC=jdbc:postgresql://host:port/name?stringtype=unspecified&amp;user=...}. */
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_JDBC", matches = ".+")
class PostgresStopTest {
    @Test
    @Timeout(20)
    void stoppingCancelsAClaimBlockedOnARowAndReleasesTheEarlierOne() throws Exception {
        try (HikariDataSource pool = new HikariDataSource()) {
            pool.setJdbcUrl(System.getenv("TEST_POSTGRES_JDBC"));
            Db db = Db.of(Storage.PGCH, new Database("main", Dialect.POSTGRES, pool, Database.TimeText.NATIVE), null, null);
            PostgresSchema.migrate(db.main());
            Parts parts = Parts.of(db);
            MonitorRows monitors = new MonitorRows(parts);
            Instant now = Instant.now();
            SyntheticCheck check = monitors.check(now);
            CheckRun earlier = monitors.enqueue(check, now);
            CheckRun blocked = monitors.enqueue(check, now);
            Executor executor = new Executor(db, parts.get(CheckRunRepository.class), parts.get(SyntheticCheckRepository.class), Map.of(), MonitorEngineTest.finisher(parts, t -> null), () -> { });
            executor.claim(now, Set.of("nothing"));

            try (Connection lock = pool.getConnection()) {
                lock.setAutoCommit(false);
                lock.createStatement().execute("SELECT id FROM check_runs WHERE id = " + blocked.id() + " FOR UPDATE");
                CompletableFuture<Integer> claim = CompletableFuture.supplyAsync(
                        () -> executor.claim(now, Set.of("http")).claimed().size(), r -> Thread.ofVirtual().start(r));
                while (db.transaction(() -> db.main().jdbc().sql("SELECT COUNT(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0")
                        .query(Integer.class).single()) == 0) {
                    Thread.sleep(5);
                }
                executor.stop(Duration.ofSeconds(5));
                assertEquals(0, claim.get(1, TimeUnit.SECONDS));
                lock.rollback();
            }
            assertEquals("queued", monitors.status(earlier));
            assertEquals("queued", monitors.status(blocked));
        }
    }
}
