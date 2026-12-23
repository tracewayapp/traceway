package com.tracewayapp.traceway.db;

/** The SQL engine behind a {@link Database}. */
public enum Dialect {
    SQLITE,
    POSTGRES,
    DUCKDB,
    CLICKHOUSE;

    public boolean isSqlite() {
        return this == SQLITE;
    }

    public boolean isPostgres() {
        return this == POSTGRES;
    }
}
