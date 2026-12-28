package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class EmbeddedInsertsTest {
    /** More than the pool has connections, so that the pool cannot keep the order either. */
    private static final int WAITING = 8;

    @Test
    void writersOfSqliteTakeTurnsInTheOrderTheyCame(@TempDir Path directory) {
        try (TelemetryDatabase databases = new TelemetryDatabase(directory, Storage.SQLITE)) {
            databases.db.telemetry().execute("CREATE TABLE turns (writer INTEGER)");
            EmbeddedInserts inserts = databases.parts.get(EmbeddedInserts.class);
            CountDownLatch first = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(1);
            List<Thread> writers = new ArrayList<>();
            writers.add(Thread.startVirtualThread(() -> inserts.write(1, connection -> {
                insert(connection.createStatement(), 0);
                first.countDown();
                await(done);
                return null;
            })));
            assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
                first.await();
                for (int i = 1; i <= WAITING; i++) {
                    int writer = i;
                    Thread thread = Thread.startVirtualThread(
                            () -> inserts.run("INSERT INTO turns VALUES (?)", List.of(writer), row -> new Object[] {row}));
                    writers.add(thread);
                    while (thread.getState() != Thread.State.WAITING) {
                        Thread.sleep(1);
                    }
                }
                done.countDown();
                for (Thread thread : writers) {
                    thread.join();
                }
            });
            assertEquals(IntStream.rangeClosed(0, WAITING).boxed().toList(),
                    databases.db.telemetry().jdbc().sql("SELECT writer FROM turns ORDER BY rowid").query(Integer.class).list());
        }
    }

    private static void insert(Statement statement, int writer) throws SQLException {
        try (statement) {
            statement.executeUpdate("INSERT INTO turns VALUES (" + writer + ")");
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
