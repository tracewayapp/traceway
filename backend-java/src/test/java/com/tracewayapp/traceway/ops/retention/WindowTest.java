package com.tracewayapp.traceway.ops.retention;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WindowTest {
    /** Go's TestTelemetryRetentionConfig. */
    @ParameterizedTest
    @CsvSource(textBlock = """
            false, '',  '',   30, SQLITE_RETENTION_DAYS
            false, 7,   '',   7,  SQLITE_RETENTION_DAYS
            false, 7,   90,   7,  SQLITE_RETENTION_DAYS
            true,  '',  '',   30, SQLITE_RETENTION_DAYS
            true,  '',  90,   90, DUCKDB_RETENTION_DAYS
            true,  7,   90,   90, DUCKDB_RETENTION_DAYS
            true,  7,   '',   7,  SQLITE_RETENTION_DAYS
            true,  7,   0,    0,  DUCKDB_RETENTION_DAYS
            true,  '',  abc,  30, DUCKDB_RETENTION_DAYS
            """)
    void telemetryWindow(boolean duckDb, String sqliteDays, String duckDbDays, int days, String variable) {
        assertEquals(new Window(days, variable), Window.telemetry(duckDb, sqliteDays, duckDbDays));
    }

    @Test
    void aRowCapNeedsAPositiveNumber() {
        assertEquals(500, Retention.maxRows(" 500 "));
        for (String none : new String[] {"", "0", "-5", "many"}) {
            assertEquals(0, Retention.maxRows(none));
        }
    }
}
