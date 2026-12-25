package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnEmbeddedStores;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.repositories.telemetry.embedded.EmbeddedSql;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@OnEmbeddedStores
class ReadDeadlineTest {
    private final Storage storage;

    ReadDeadlineTest(Storage storage) {
        this.storage = storage;
    }

    private static List<Long> count(TelemetryDatabase database, long rows) {
        return database.parts.get(EmbeddedSql.class).list(
                Sql.of("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < ?) SELECT COUNT(*) AS c FROM n", rows),
                row -> row.number("c"));
    }

    /** Interrupted more often than the pool has connections: each has to come back, or a later read would wait for good. */
    @Test
    void interruptsAStatementAndFreesItsConnection(@TempDir Path dir) {
        try (TelemetryDatabase database = new TelemetryDatabase(dir, storage)) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                for (int i = 0; i < 12; i++) {
                    assertThrows(DeadlineExceededException.class,
                            () -> ReadDeadline.within(Duration.ofMillis(50), () -> count(database, 1_000_000_000_000L)));
                }
                assertEquals(List.of(5L), ReadDeadline.within(Duration.ofSeconds(5), () -> count(database, 5)));
                assertEquals(List.of(5L), count(database, 5));
            });
        }
    }

    @Test
    void anInnerDeadlineOnlyShortens(@TempDir Path dir) {
        try (TelemetryDatabase database = new TelemetryDatabase(dir, storage)) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(DeadlineExceededException.class,
                    () -> ReadDeadline.within(Duration.ofMillis(100),
                            () -> ReadDeadline.within(Duration.ofMinutes(5), () -> count(database, 1_000_000_000_000L)))));
        }
    }

    /** Cancels the query shortly after its read has begun. */
    static void assertCanceled(Executable read) {
        for (int i = 0; i < 12; i++) {
            Interruption query = Interruption.untilCanceled();
            Thread.startVirtualThread(() -> {
                LockSupport.parkNanos(20_000_000);
                query.cancel();
            });
            assertThrows(ReadCanceledException.class, () -> ReadDeadline.within(query, () -> {
                read.execute();
                return null;
            }));
        }
    }

    @Test
    void aCanceledQueryStopsItsStatement(@TempDir Path dir) {
        try (TelemetryDatabase database = new TelemetryDatabase(dir, storage)) {
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                assertCanceled(() -> count(database, 1_000_000_000_000L));
                assertCanceled(() -> ReadDeadline.within(Duration.ofMinutes(5), () -> count(database, 1_000_000_000_000L)));
                assertEquals(List.of(5L), count(database, 5));
            });
        }
    }

    @Test
    void anEngineInsideTheBlockEndsWithItsQuery() {
        Interruption query = Interruption.untilCanceled();
        Interruption engine = ReadDeadline.within(query, () -> ReadDeadline.interruption(Duration.ofSeconds(30)));
        assertFalse(engine.isCanceled());
        query.cancel();
        assertTrue(engine.isCanceled());
    }
}
