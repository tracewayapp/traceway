package com.tracewayapp.traceway.telemetry.read;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.telemetry.OnEmbeddedStores;
import com.tracewayapp.traceway.telemetry.TelemetryDatabase;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@OnEmbeddedStores
class ReadDeadlineTest {
    private final Storage storage;

    ReadDeadlineTest(Storage storage) {
        this.storage = storage;
    }

    private static List<Long> count(long rows) {
        return Sql.of("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < ?) SELECT COUNT(*) AS c FROM n", rows)
                .list(row -> row.number("c"));
    }

    /** Interrupted more often than the pool has connections: each has to come back, or a later read would wait for good. */
    @Test
    void interruptsAStatementAndFreesItsConnection(@TempDir Path dir) {
        try (TelemetryDatabase database = new TelemetryDatabase(dir, storage)) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                for (int i = 0; i < 12; i++) {
                    assertThrows(DeadlineExceededException.class,
                            () -> ReadDeadline.within(Duration.ofMillis(50), () -> count(1_000_000_000_000L)));
                }
                assertEquals(List.of(5L), ReadDeadline.within(Duration.ofSeconds(5), () -> count(5)));
                assertEquals(List.of(5L), count(5));
            });
        }
    }

    @Test
    void anInnerDeadlineOnlyShortens(@TempDir Path dir) {
        try (TelemetryDatabase database = new TelemetryDatabase(dir, storage)) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(DeadlineExceededException.class,
                    () -> ReadDeadline.within(Duration.ofMillis(100),
                            () -> ReadDeadline.within(Duration.ofMinutes(5), () -> count(1_000_000_000_000L)))));
        }
    }
}
