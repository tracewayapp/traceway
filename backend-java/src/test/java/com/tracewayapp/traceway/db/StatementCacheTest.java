package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.DatabaseSettings;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.sqlite.SQLiteConnection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StatementCacheTest {
    @TempDir
    Path directory;
    private Connections.DuckDb duckDb;

    @AfterEach
    void close() throws Exception {
        if (duckDb != null) {
            duckDb.close();
        }
    }

    private Database open(Dialect dialect) throws SQLException {
        DatabaseSettings settings = TestDatabases.settings(directory.resolve("t.db").toString());
        Database database;
        if (dialect == Dialect.DUCKDB) {
            duckDb = Connections.openDuckDbTelemetry(settings);
            database = duckDb.database();
        } else {
            database = Connections.openSqliteTelemetry(settings.sqlite());
        }
        database.execute("CREATE TABLE items (id INTEGER, name VARCHAR, seen TIMESTAMP)");
        return database;
    }

    private static long count(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setObject(i + 1, values[i]);
            }
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next());
                return rows.getLong(1);
            }
        }
    }

    private static void insert(Connection connection, int from, int to) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO items VALUES (?, ?, ?)")) {
            for (int i = from; i < to; i++) {
                statement.setInt(1, i);
                statement.setString(2, "n" + i);
                statement.setObject(3, LocalDateTime.of(2026, 1, 1, 0, 0).plusMinutes(i).toString());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    /** DuckDB 1.5 fails here: it runs a kept statement with the statistics the table had when it was planned. */
    @ParameterizedTest
    @EnumSource(names = {"SQLITE", "DUCKDB"})
    void aReusedStatementSeesLaterRows(Dialect dialect) throws Exception {
        try (Database database = open(dialect); Connection connection = database.dataSource().getConnection()) {
            String above = "SELECT COUNT(*) FROM items WHERE id > ?";
            String constant = "SELECT COUNT(*) FROM items WHERE id > 5000";
            String largest = "SELECT MAX(id) FROM items WHERE name LIKE ?";
            String unnamed = "SELECT COUNT(*) FROM items WHERE name IS NULL";
            String groups = "SELECT COUNT(*) FROM (SELECT id FROM items GROUP BY id)";
            String joined = "SELECT COUNT(*) FROM items a JOIN items b ON a.id = b.id AND a.name = b.name";
            assertEquals(0, count(connection, constant));
            assertEquals(0, count(connection, unnamed));
            for (int round = 0; round < 6; round++) {
                insert(connection, round * 3000, (round + 1) * 3000);
                int rows = (round + 1) * 3000;
                assertEquals(rows - 101, count(connection, above, 100));
                assertEquals(Math.max(0, rows - 5001), count(connection, constant));
                assertEquals(rows - 1, count(connection, largest, "n%"));
                assertEquals(rows, count(connection, groups));
                assertEquals(rows, count(connection, joined));
            }
            for (int round = 1; round < 4; round++) {
                database.execute("INSERT INTO items (id) VALUES (-1)");
                assertEquals(round, count(connection, unnamed));
            }
            try (Connection other = dialect == Dialect.DUCKDB ? database.dataSource().getConnection() : null) {
                if (other != null) {
                    insert(other, 18000, 19000);
                    assertEquals(18899, count(connection, above, 100));
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"SQLITE", "DUCKDB"})
    void twoReadersOfOneTextDoNotShareAStatement(Dialect dialect) throws Exception {
        String sql = "SELECT id FROM items WHERE id >= ? ORDER BY id";
        try (Database database = open(dialect); Connection connection = database.dataSource().getConnection()) {
            insert(connection, 0, 10);
            for (int round = 0; round < 2; round++) {
                try (PreparedStatement outer = connection.prepareStatement(sql); PreparedStatement inner = connection.prepareStatement(sql)) {
                    outer.setInt(1, 0);
                    inner.setInt(1, 5);
                    try (ResultSet a = outer.executeQuery(); ResultSet b = inner.executeQuery()) {
                        assertTrue(a.next() && b.next() && a.next());
                        assertEquals(1, a.getInt(1));
                        assertEquals(5, b.getInt(1));
                    }
                }
            }
        }
    }

    /** Rows nobody closed would keep a read transaction open, and a null must replace the last value. */
    @ParameterizedTest
    @EnumSource(names = {"SQLITE", "DUCKDB"})
    void aStatementComesBackClean(Dialect dialect) throws Exception {
        String sql = "SELECT id FROM items WHERE id >= ? ORDER BY id";
        try (Database database = open(dialect); Connection connection = database.dataSource().getConnection()) {
            insert(connection, 0, 10);
            PreparedStatement first = connection.prepareStatement(sql);
            first.setInt(1, 3);
            assertTrue(first.executeQuery().next());
            first.close();
            assertTrue(first.isClosed());
            first.close();
            try (PreparedStatement second = connection.prepareStatement(sql)) {
                second.setObject(1, null);
                assertFalse(second.executeQuery().next());
            }
            database.execute("DROP TABLE items");
            assertThrows(SQLException.class, () -> count(connection, sql, 1));
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"SQLITE", "DUCKDB"})
    void moreTextsThanItKeeps(Dialect dialect) throws Exception {
        try (Database database = open(dialect)) {
            try (Connection connection = database.dataSource().getConnection()) {
                for (int i : Stream.iterate(0, n -> n < 300, n -> n + 1).toList()) {
                    assertEquals(i % 150, count(connection, "SELECT " + i % 150));
                }
            }
        }
        if (dialect == Dialect.DUCKDB) {
            // The file is free again: another process could open it.
            duckDb.close();
            openFromAnotherProcess();
        }
    }

    private void openFromAnotherProcess() throws Exception {
        Process other = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), OpenFile.class.getName(), directory.resolve("t_telemetry.duckdb").toString())
                .inheritIO().start();
        assertEquals(0, other.waitFor());
    }

    static final class OpenFile {
        public static void main(String[] args) throws SQLException {
            java.sql.DriverManager.getConnection("jdbc:duckdb:" + args[0]).close();
        }
    }

    /** SQLite clears an interrupt only when no statement is active, and an insert waits in the cache for its next use. */
    @Test
    void anInterruptDoesNotOutliveItsQuery() throws Exception {
        try (Database database = open(Dialect.SQLITE); Connection connection = database.dataSource().getConnection()) {
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO items (id) VALUES (?)")) {
                insert.setInt(1, 1);
                insert.executeUpdate();
            }
            connection.unwrap(SQLiteConnection.class).getDatabase().interrupt();
            assertEquals(1, count(connection, "SELECT COUNT(*) FROM items"));
        }
    }

    /** A statement that kept its rows would hold the database as it was, and the next write would fail as out of date. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStatementGivenBackLeavesNoRowsOpen(boolean asksForRows) throws Exception {
        try (Database database = Connections.openSqliteMain(TestDatabases.settings(directory.resolve("m.db").toString()).sqlite());
                Connection other = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("m.db"))) {
            database.execute("CREATE TABLE items (id INTEGER, name VARCHAR, seen TIMESTAMP)");
            try (Connection connection = database.dataSource().getConnection()) {
                insert(connection, 0, 10);
                try (PreparedStatement statement = connection.prepareStatement("SELECT id FROM items")) {
                    assertTrue(statement.execute());
                    if (asksForRows) {
                        assertTrue(statement.getResultSet().next());
                    }
                }
                insert(other, 10, 20);
                insert(connection, 20, 30);
                assertEquals(30, count(connection, "SELECT COUNT(*) FROM items"));
            }
        }
    }
}
