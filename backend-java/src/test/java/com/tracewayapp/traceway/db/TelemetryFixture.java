package com.tracewayapp.traceway.db;

import java.nio.file.Path;
import org.sqlite.SQLiteDataSource;

/** A migrated SQLite telemetry database of its own for a test. */
public final class TelemetryFixture {
    private TelemetryFixture() {}

    public static Database create(Path directory) {
        SQLiteDataSource source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("telemetry.db"));
        Database database = new Database("telemetry", Dialect.SQLITE, source, Database.TimeText.GO_STRING);
        Migrations.runEmbedded(database, "sqlite_telemetry", Migrations.SQLITE_TRACKING_DDL);
        return database;
    }
}
