package com.tracewayapp.traceway.config;

/**
 * How long things are kept.
 *
 * @param sqlite        telemetry in SQLite
 * @param duckDb        telemetry in DuckDB, as long as in SQLite unless it has a setting of its own
 * @param maxLogRecords the most log records that are kept, 0 for any number
 */
public record RetentionSettings(Window sqlite, Window duckDb, Window recordings, Window profiles, Window screenshots,
        int maxLogRecords) {
    private static final int DEFAULT_DAYS = 30;

    /**
     * @param days     0 for ever
     * @param variable the environment variable that says so
     */
    public record Window(int days, String variable) {
        public boolean forever() {
            return days == 0;
        }
    }

    static RetentionSettings of(Variables env) {
        Window sqlite = window(env, "SQLITE_RETENTION_DAYS");
        return new RetentionSettings(
                sqlite,
                env.text("DUCKDB_RETENTION_DAYS").isBlank() ? sqlite : window(env, "DUCKDB_RETENTION_DAYS"),
                window(env, "SESSION_RECORDING_RETENTION_DAYS"),
                window(env, "PROFILE_RETENTION_DAYS"),
                window(env, "SYNTHETICS_SCREENSHOT_RETENTION_DAYS"),
                env.number("LOG_RECORDS_MAX_ROWS", 0, 0));
    }

    private static Window window(Variables env, String variable) {
        return new Window(env.number(variable, 0, DEFAULT_DAYS), variable);
    }
}
