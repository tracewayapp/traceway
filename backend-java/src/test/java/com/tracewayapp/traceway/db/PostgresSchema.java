package com.tracewayapp.traceway.db;

/** Migrates a PostgreSQL main database without a ClickHouse next to it. */
public final class PostgresSchema {
    private PostgresSchema() {}

    public static void migrate(Database db) {
        Migrations.runPostgres(db);
    }
}
