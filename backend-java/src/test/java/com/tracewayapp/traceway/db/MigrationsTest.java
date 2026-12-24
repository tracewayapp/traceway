package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Storage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrationsTest {
    @Test
    void splitsOutsideQuotesLikeGo() {
        assertEquals(List.of("a", " 'x;y'", " \"p;q\"", ""), Migrations.splitStatements("a; 'x;y'; \"p;q\";"));
        assertEquals(List.of("'it''s;'"), Migrations.splitStatements("'it''s;'"));
    }

    @Test
    void appliesEveryFileOnceWithGosLedger(@TempDir Path dir) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dir.resolve("main.db"));
        Database db = new Database("main", Dialect.SQLITE, ds, Database.TimeText.GO_STRING);
        Db.install(db, null, null, Storage.SQLITE);
        Migrations.runEmbedded(db, "sqlite", Migrations.SQLITE_TRACKING_DDL);
        Migrations.runEmbedded(db, "sqlite", Migrations.SQLITE_TRACKING_DDL);
        List<String> files = Migrations.files("sqlite");
        assertTrue(files.size() > 90);
        List<String> applied = db.withHandle(h -> h.createQuery("SELECT version FROM schema_migrations ORDER BY version").mapTo(String.class).list());
        assertEquals(files.stream().map(f -> f.replace(".up.sql", "")).toList(), applied);
    }

    @Test
    void storedTimesUseGosFormats() {
        Instant t = Instant.parse("2026-12-23T21:07:21.613897332Z");
        assertEquals("2026-12-23 21:07:21.613897332 +0000 UTC", SqlTimes.goString(t));
        assertEquals("2026-12-23T21:07:21.613897332Z", SqlTimes.fixedNano(t));
        assertEquals(t, SqlTimes.parse("2026-12-23 21:07:21.613897332 +0000 UTC"));
        assertEquals(t, SqlTimes.parse("2026-12-23T21:07:21.613897332Z"));
        assertEquals(Instant.parse("2026-12-23T21:07:21Z"), SqlTimes.parse("2026-12-23 21:07:21"));
        assertEquals(Instant.parse("2026-12-23T19:07:21Z"), SqlTimes.parse("2026-12-23 21:07:21 +0200 EET"));
        assertEquals(Instant.parse("2026-12-23T21:07:21.5Z"), SqlTimes.parse("2026-12-23 21:07:21.5+00"));
        assertEquals(Instant.parse("2026-12-23T00:00:00Z"), SqlTimes.parse("2026-12-23"));
    }

    @Test
    void golangMigrateLockId() {
        // golang-migrate's GenerateAdvisoryLockId("postgres", "public", "schema_migrations").
        assertEquals(143310882L, PostgresMigrations.advisoryLockId("postgres", "public", "schema_migrations"));
    }
}
