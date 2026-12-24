package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Storage;

import java.io.IOException;
import java.util.UUID;

/** A migrated ClickHouse database of its own, on the server at {@code TEST_CLICKHOUSE_URL}, as the installed telemetry store. */
public final class ClickHouseSchema implements AutoCloseable {
    private final ClickHouse server;
    private final String name = "test_" + UUID.randomUUID().toString().replace("-", "");

    public ClickHouseSchema() throws IOException {
        server = open("default");
        server.exec("CREATE DATABASE " + name);
        ClickHouse database = open(name);
        Migrations.runClickHouse(database);
        Db.install(null, null, database, Storage.PGCH);
    }

    private static ClickHouse open(String database) {
        return new ClickHouse(System.getenv("TEST_CLICKHOUSE_URL"), "default", System.getenv("TEST_CLICKHOUSE_PASSWORD"), database);
    }

    @Override
    public void close() throws IOException {
        server.exec("DROP DATABASE " + name + " SYNC");
    }
}
