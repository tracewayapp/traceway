package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.db.ClickHouseSchema;
import com.tracewayapp.traceway.repositories.telemetry.clickhouse.ClickHouseSql;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeout;

@EnabledIfEnvironmentVariable(named = "TEST_CLICKHOUSE_URL", matches = ".+")
class ClickHouseCancelLiveTest {
    private static final String SCAN = "SELECT count() FROM numbers(1000000000000000) WHERE sipHash64(number) = 1";

    @Test
    void aCanceledQueryStopsItsStatement() throws Exception {
        try (ClickHouseSchema database = new ClickHouseSchema()) {
            assertTimeout(Duration.ofSeconds(30), () -> ReadDeadlineTest.assertCanceled(() -> database.parts.get(ClickHouseSql.class).number(Sql.of(SCAN))));
            assertFalse(Thread.currentThread().isInterrupted());
            long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (running(database) > 0 && System.nanoTime() < end) {
                LockSupport.parkNanos(100_000_000);
            }
            assertEquals(0, running(database));
        }
    }

    private static long running(ClickHouseSchema database) {
        return database.parts.get(ClickHouseSql.class).number(Sql.of("SELECT count() FROM system.processes WHERE query LIKE '%sipHash64(number) = 1%'"
                + " AND query NOT LIKE '%system.processes%' AND current_database = currentDatabase()"));
    }
}
