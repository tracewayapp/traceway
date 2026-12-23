package com.tracewayapp.traceway.ops.retention;

/** How long rows or files are kept; 0 days keeps them forever. */
record Window(int days, String variable) {
    static final int DEFAULT_DAYS = 30;

    /** Anything but a whole number of days is the default, so a typo does not delete or keep everything. */
    static Window of(String value, String variable) {
        try {
            int days = Integer.parseInt(value.trim());
            return new Window(days < 0 ? DEFAULT_DAYS : days, variable);
        } catch (NumberFormatException e) {
            return new Window(DEFAULT_DAYS, variable);
        }
    }

    /** DUCKDB_RETENTION_DAYS wins on DuckDB when it is set; deployments that only set the SQLite variable keep their window. */
    static Window telemetry(boolean duckDb, String sqliteDays, String duckDbDays) {
        return duckDb && !duckDbDays.isBlank() ? of(duckDbDays, "DUCKDB_RETENTION_DAYS") : of(sqliteDays, "SQLITE_RETENTION_DAYS");
    }

    boolean forever() {
        return days == 0;
    }
}
