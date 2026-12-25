package com.tracewayapp.traceway.db;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(OutputCaptureExtension.class)
class SqliteTelemetryFileTest {
    private static final int INCREMENTAL = 2;

    @TempDir
    Path directory;

    private Database open() {
        return Connections.openSqliteTelemetry(TestDatabases.settings(directory.resolve("traceway.db").toString()).sqlite());
    }

    private static <T> T pragma(Database database, String name, Class<T> type) {
        return database.jdbc().sql("PRAGMA " + name).query(type).single();
    }

    @Test
    void aNewFileGivesPagesBackAndStillDoesWhenItIsOpenedAgain(CapturedOutput output) throws IOException {
        for (int i = 0; i < 2; i++) {
            Database database = open();
            assertEquals(INCREMENTAL, pragma(database, "auto_vacuum", Integer.class));
            assertEquals("wal", pragma(database, "journal_mode", String.class));
            database.close();
        }
        assertFalse(output.getAll().contains("auto-vacuum"));
    }

    @Test
    void aNewConnectionReadsWhileAnotherOneWrites() throws Exception {
        Database database = open();
        database.execute("CREATE TABLE probe (id INTEGER)");
        try (Connection writer = database.dataSource().getConnection(); Statement statement = writer.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            try (Database reader = open()) {
                assertEquals(0, reader.jdbc().sql("SELECT count(*) FROM probe").query(Integer.class).single());
            }
            statement.execute("ROLLBACK");
        }
        database.close();
    }

    @Test
    void anOlderFileKeepsItsRowsAndIsReported(CapturedOutput output) throws SQLException, IOException {
        try (Connection old = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("traceway_telemetry.db"));
                Statement statement = old.createStatement()) {
            statement.execute("PRAGMA journal_mode = WAL");
            statement.execute("CREATE TABLE probe (id INTEGER)");
            statement.execute("INSERT INTO probe VALUES (1), (2)");
        }
        Database database = open();
        assertEquals(0, pragma(database, "auto_vacuum", Integer.class));
        assertEquals(List.of(1, 2), database.jdbc().sql("SELECT id FROM probe").query(Integer.class).list());
        assertTrue(output.getAll().contains("WARNING: " + directory.resolve("traceway_telemetry.db")
                + " was created without auto-vacuum, so the file does not shrink when retention deletes rows (0 MB unused now)."), output.getAll());
        database.close();
    }
}
