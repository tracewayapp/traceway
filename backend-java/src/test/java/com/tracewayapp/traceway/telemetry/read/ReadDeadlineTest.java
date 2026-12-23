package com.tracewayapp.traceway.telemetry.read;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.tracewayapp.traceway.telemetry.TelemetryDatabase;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReadDeadlineTest {
    private static List<Long> count(long rows) {
        return Sql.of("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < ?) SELECT COUNT(*) AS c FROM n", rows)
                .list(row -> row.number("c"));
    }

    /** The one connection of the test's pool has to come back, or the read after it would wait for good. */
    @Test
    void interruptsAStatementAndFreesItsConnection(@TempDir Path dir) {
        try (TelemetryDatabase database = new TelemetryDatabase(dir)) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertThrows(DeadlineExceededException.class,
                        () -> ReadDeadline.within(Duration.ofMillis(100), () -> count(1_000_000_000_000L)));
                assertEquals(List.of(5L), ReadDeadline.within(Duration.ofSeconds(5), () -> count(5)));
                assertEquals(List.of(5L), count(5));
            });
        }
    }

    @Test
    void anInnerDeadlineOnlyShortens(@TempDir Path dir) {
        try (TelemetryDatabase database = new TelemetryDatabase(dir)) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(DeadlineExceededException.class,
                    () -> ReadDeadline.within(Duration.ofMillis(100),
                            () -> ReadDeadline.within(Duration.ofMinutes(5), () -> count(1_000_000_000_000L)))));
        }
    }
}
