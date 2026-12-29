package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.DatabaseSettings;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.Driver;
import org.springframework.dao.DataAccessException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Needs a database, in which it stores nothing: {@code TEST_POSTGRES_JDBC=jdbc:postgresql://host:port/name?user=...}. */
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_JDBC", matches = ".+")
class PostgresConnectionsTest {
    private static final int TIMEOUT = 5;

    private static PostgresConnections connections() {
        return connections(Driver.parseURL(System.getenv("TEST_POSTGRES_JDBC"), null).getProperty("PGDBNAME"));
    }

    private static PostgresConnections connections(String database) {
        Properties at = Driver.parseURL(System.getenv("TEST_POSTGRES_JDBC"), null);
        return new PostgresConnections(settings(at, at.getProperty("PGHOST"), at.getProperty("PGPORT"), database),
                new Properties());
    }

    private static DatabaseSettings.Postgres settings(Properties at, String host, String port, String database) {
        return new DatabaseSettings.Postgres(host, port, database, at.getProperty("user"), at.getProperty("password", ""),
                "disable");
    }

    private static long number(Connection connection, String query) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(query)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    @Test
    void aConnectionThatWasCheckedStillWorks() throws SQLException {
        try (Connection connection = connections().getConnection()) {
            for (int i = 0; i < 5; i++) {
                assertTrue(connection.isValid(TIMEOUT));
                assertEquals(i, number(connection, "SELECT " + i));
            }
        }
    }

    @Test
    void noticesThatTheServerEndedAConnection() throws Exception {
        try (Connection connection = connections().getConnection(); Connection other = connections().getConnection()) {
            assertTrue(connection.isValid(TIMEOUT));
            long process = number(connection, "SELECT pg_backend_pid()");
            number(other, "SELECT pg_terminate_backend(" + process + ")::int");
            while (number(other, "SELECT count(*) FROM pg_stat_activity WHERE pid = " + process) > 0) {
                Thread.sleep(5);
            }
            assertFalse(connection.isValid(TIMEOUT));
            assertTrue(other.isValid(TIMEOUT));
        }
    }

    @Test
    void aClosedConnectionIsNotValid() throws SQLException {
        Connection connection = connections().getConnection();
        connection.close();
        assertFalse(connection.isValid(TIMEOUT));
    }

    @Test
    void saysWhyTheServerRefuses() {
        PostgresConnections none = connections("no_such_database");
        assertEquals("3D000", assertThrows(SQLException.class, none::getConnection).getSQLState());
    }

    /** Something between the server and the database that forgets connections without telling anybody. */
    private static final class Relay implements AutoCloseable {
        private final ServerSocket entry = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final Properties database = Driver.parseURL(System.getenv("TEST_POSTGRES_JDBC"), null);
        private final Set<Socket> known = ConcurrentHashMap.newKeySet();

        Relay() throws IOException {
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try {
                        Socket client = entry.accept();
                        Socket server = new Socket(database.getProperty("PGHOST"),
                                Integer.parseInt(database.getProperty("PGPORT")));
                        known.add(client);
                        Thread.ofVirtual().start(() -> pass(client, server, client));
                        Thread.ofVirtual().start(() -> pass(server, client, client));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        private void pass(Socket from, Socket to, Socket client) {
            byte[] bytes = new byte[8192];
            try (from; to) {
                for (int size = from.getInputStream().read(bytes); size > 0 && known.contains(client);
                        size = from.getInputStream().read(bytes)) {
                    to.getOutputStream().write(bytes, 0, size);
                }
            } catch (IOException e) {
                // One of them is closed.
            }
        }

        Database open() {
            return Connections.openPostgres(settings(database, "127.0.0.1", Integer.toString(entry.getLocalPort()),
                    database.getProperty("PGDBNAME")));
        }

        /** The pool does not check a connection that came back in the same millisecond. */
        void forget() throws InterruptedException {
            known.clear();
            Thread.sleep(2);
        }

        @Override
        public void close() throws IOException {
            entry.close();
        }
    }

    private static long read(Database database) {
        return database.jdbc().sql("SELECT 7").query(Long.class).single();
    }

    /** Several connections that were all in use a moment ago. */
    private static void warm(Database database) throws Exception {
        CountDownLatch together = new CountDownLatch(8);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<?> each : IntStream.range(0, 8).mapToObj(_ -> threads.submit(() -> database.inTransaction(() -> {
                read(database);
                together.countDown();
                together.await();
                return null;
            }))).toList()) {
                each.get();
            }
        }
    }

    @Test
    void aReadWhoseConnectionWasDroppedIsSentAgain() throws Exception {
        try (Relay relay = new Relay(); Database database = relay.open()) {
            for (int round = 0; round < 3; round++) {
                warm(database);
                relay.forget();
                for (int i = 0; i < 10; i++) {
                    assertEquals(7, read(database));
                }
            }
        }
    }

    @Test
    void aTransactionBeginsOnAConnectionThatAnswers() throws Exception {
        try (Relay relay = new Relay(); Database database = relay.open()) {
            warm(database);
            relay.forget();
            for (int i = 0; i < 10; i++) {
                assertEquals(7, database.inTransaction(() -> read(database)));
            }
        }
    }

    @Test
    void aTransactionThatLosesItsConnectionFails() throws Exception {
        try (Relay relay = new Relay(); Database database = relay.open()) {
            assertThrows(DataAccessException.class, () -> database.inTransaction(() -> {
                read(database);
                relay.forget();
                return read(database);
            }));
            assertEquals(7, read(database));
        }
    }
}
