package com.tracewayapp.traceway.config;

/**
 * The databases of an installation. The launcher selects them with {@code -Dtraceway.storage}; there are no other combinations.
 */
public enum Storage {
    /** SQLite for everything. */
    SQLITE,
    /** SQLite for the main database, DuckDB for telemetry. */
    DUCKDB,
    /** PostgreSQL for the main database, ClickHouse for telemetry. */
    PGCH;

    /** Tells the beans which databases there are. */
    public static final String PROPERTY = "traceway.storage";

    /** From {@code -Dtraceway.storage} or {@code TRACEWAY_STORAGE}; SQLite when neither is set. */
    public static Storage fromSystem() {
        String v = System.getProperty(PROPERTY);
        if (v == null || v.isBlank()) {
            v = System.getenv("TRACEWAY_STORAGE");
        }
        if (v == null || v.isBlank()) {
            return SQLITE;
        }
        return switch (v.trim().toLowerCase()) {
            case "sqlite" -> SQLITE;
            case "duckdb", "telemetry_duckdb" -> DUCKDB;
            case "pgch", "pg", "postgres", "clickhouse" -> PGCH;
            default -> throw new IllegalArgumentException("unknown traceway.storage " + v + " (sqlite, duckdb or pgch)");
        };
    }
}
