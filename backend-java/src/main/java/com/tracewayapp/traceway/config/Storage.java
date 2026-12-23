package com.tracewayapp.traceway.config;

/**
 * The storage combination, which the Go server selects with build tags and this server at runtime (the launcher
 * passes {@code -Dtraceway.storage}). Only the three combinations the Go build supports exist.
 */
public enum Storage {
    /** No tags: SQLite main database, SQLite telemetry database. */
    SQLITE,
    /** {@code telemetry_duckdb}: SQLite main database, DuckDB telemetry database. */
    DUCKDB,
    /** {@code transactional_pg telemetry_ch}: PostgreSQL main database, ClickHouse telemetry. */
    PGCH;

    /** From {@code -Dtraceway.storage} or {@code TRACEWAY_STORAGE}; SQLite when neither is set. */
    public static Storage fromSystem() {
        String v = System.getProperty("traceway.storage");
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
