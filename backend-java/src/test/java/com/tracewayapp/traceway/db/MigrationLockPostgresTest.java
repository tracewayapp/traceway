package com.tracewayapp.traceway.db;

import com.sun.net.httpserver.HttpServer;
import com.tracewayapp.traceway.config.Storage;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Needs a database, in which it stores nothing: {@code TEST_POSTGRES_JDBC=jdbc:postgresql://host:port/name?user=...}. */
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_JDBC", matches = ".+")
class MigrationLockPostgresTest {
    private static final String WAITING = "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND objid = "
            + PostgresMigrations.LOCK + " AND NOT granted";

    @Test
    void clickHouseIsMigratedByOneServerAtATime() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        HttpServer clickHouse = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        clickHouse.createContext("/", exchange -> {
            asked.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        clickHouse.start();
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl(System.getenv("TEST_POSTGRES_JDBC"));
        Db db = Db.of(Storage.PGCH, new Database("main", Dialect.POSTGRES, source, Database.TimeText.NATIVE), null,
                new ClickHouse("http://127.0.0.1:" + clickHouse.getAddress().getPort(), "default", "", "default", AsyncInserts.OFF));
        try (Connection other = DriverManager.getConnection(System.getenv("TEST_POSTGRES_JDBC"));
                Statement statement = other.createStatement()) {
            statement.execute("SELECT pg_advisory_lock(" + PostgresMigrations.LOCK + ")");
            Thread server = Thread.startVirtualThread(() -> {
                try {
                    db.migrate();
                } catch (Exception e) {
                    // The stand-in for ClickHouse refuses the first statement.
                }
            });
            assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
                while (waiting(statement) == 0 && server.isAlive()) {
                    Thread.sleep(5);
                }
                assertEquals(0, asked.get());
                statement.execute("SELECT pg_advisory_unlock(" + PostgresMigrations.LOCK + ")");
                server.join();
            });
            assertTrue(asked.get() > 0);
        } finally {
            clickHouse.stop(0);
        }
    }

    private static int waiting(Statement statement) throws Exception {
        try (ResultSet row = statement.executeQuery(WAITING)) {
            row.next();
            return row.getInt(1);
        }
    }
}
