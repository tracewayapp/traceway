package com.tracewayapp.traceway.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.alerting.ClosesDatabases;
import com.tracewayapp.traceway.alerting.NotificationMessage;
import com.tracewayapp.traceway.alerting.TestServer;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/** The scenarios of {@code outbox_sqlite_test.go}. */
@ExtendWith(ClosesDatabases.class)
class DrainTest {
    private final List<String> sent = Collections.synchronizedList(new ArrayList<>());
    private final List<String> finished = Collections.synchronizedList(new ArrayList<>());
    private volatile Exception failure;

    @BeforeEach
    void start(@TempDir Path dir) throws Exception {
        new TestServer(dir, Map.of());
        Drain.configure((type, config, msg) -> {
            sent.add(type + " " + config.text() + " " + msg.subject());
            if (failure != null) {
                throw failure;
            }
        }, (row, status, error) -> finished.add(status + " " + error));
    }

    @AfterEach
    void stop() throws Exception {
        TestServer.close();
    }

    private static int enqueue(String kind, Instant notBefore, String cancelKey) {
        return Db.transaction(tx -> Outbox.enqueue(tx, new Outbox.Delivery(kind, "slack", new RawJson("{\"webhookUrl\":\"x\"}"),
                NotificationMessage.of("hello", "body", "critical", "", null), notBefore, cancelKey, null,
                kind.equals(OutboxDelivery.KIND_RULE) ? 7 : null, null, "")));
    }

    private static int enqueue() {
        return enqueue(OutboxDelivery.KIND_RULE, null, "");
    }

    private static Optional<OutboxDelivery> find(int id) {
        return Db.transaction(tx -> tx.createQuery("SELECT * FROM notification_outbox WHERE id = :id").bind("id", id)
                .mapTo(OutboxDelivery.class).findOne());
    }

    private static OutboxDelivery row(int id) {
        return find(id).orElseThrow();
    }

    private static boolean markSending(int id, Instant now) {
        return Db.transaction(tx -> OutboxRepository.get().markSending(tx, id, now));
    }

    private static int due(Instant at) {
        return Db.<Integer, RuntimeException>transaction(tx -> OutboxRepository.get().findDue(tx, at, 10).size());
    }

    @Test
    void rowsAreDueAtTheirTime() {
        Instant now = Instant.now();
        enqueue();
        enqueue(OutboxDelivery.KIND_PAGE, now.plus(Duration.ofMinutes(30)), "");
        assertEquals(1, due(now.plusSeconds(1)));
        assertEquals(2, due(now.plus(Duration.ofMinutes(30)).plusSeconds(1)));
    }

    @Test
    void sendsAndRecords() {
        int id = enqueue();
        Drain.drainOnce(Instant.now());
        assertEquals(List.of("slack {\"webhookUrl\":\"x\"} hello"), sent);
        assertEquals("sent", row(id).status());
        assertNotNull(row(id).sentAt());
        assertEquals(List.of("sent "), finished);
    }

    @Test
    void backsOffFourTimesThenFails() {
        failure = new Exception("boom");
        int id = enqueue();
        Instant now = Instant.now();
        for (int minutes : new int[] {1, 5, 15, 60}) {
            Drain.drainOnce(now);
            OutboxDelivery row = row(id);
            assertEquals("pending", row.status());
            long delay = Duration.between(Instant.now(), row.nextAttemptAt()).toSeconds();
            assertTrue(Math.abs(delay - minutes * 60L) <= 60, minutes + "m, was " + delay + "s");
            now = row.nextAttemptAt().plusSeconds(1);
        }
        assertEquals(4, row(id).attempts());
        Drain.drainOnce(now);
        assertEquals("failed", row(id).status());
        assertEquals("boom", row(id).lastError());
        assertEquals(List.of("failed boom"), finished);
    }

    @Test
    void aPermanentErrorIsNotRetried() {
        failure = new PermanentException("rejected");
        int id = enqueue();
        Drain.drainOnce(Instant.now());
        assertEquals("failed", row(id).status());
        assertEquals(1, row(id).attempts());
        assertEquals("rejected", row(id).lastError());
    }

    @Test
    void aClaimLostToACrashIsTakenAgain() {
        int id = enqueue();
        Instant now = Instant.now();
        assertTrue(markSending(id, now));
        Drain.drainOnce(now.plus(Duration.ofMinutes(1)));
        assertEquals(List.of(), sent);
        Drain.drainOnce(now.plus(Duration.ofMinutes(5)).plusSeconds(1));
        assertEquals(1, sent.size());
        assertEquals("sent", row(id).status());
        assertEquals(2, row(id).attempts());
    }

    @Test
    void aCancelWinsAgainstASendInFlight() {
        Instant now = Instant.now();
        int id = enqueue(OutboxDelivery.KIND_PAGE, null, Outbox.pageCancelKey(2));
        assertTrue(markSending(id, now));
        Db.transaction(tx -> {
            Outbox.cancelByKey(tx, Outbox.pageCancelKey(2));
            return null;
        });
        boolean won = Db.transaction(tx -> OutboxRepository.get().markSent(tx, id, now));
        assertFalse(won);
        assertEquals("cancelled", row(id).status());
    }

    private static int old(String status, int days) {
        int id = enqueue();
        Instant at = Instant.now().minus(Duration.ofDays(days));
        Db.transaction(tx -> tx.execute("UPDATE notification_outbox SET status = ?, created_at = ?, next_attempt_at = ? WHERE id = ?",
                status, at, at, id));
        return id;
    }

    @Test
    void prunesFinishedRowsOnly() {
        enqueue();
        assertTrue(Db.transaction(tx -> OutboxRepository.get().lastEnqueuedPerRule(tx)).containsKey(7));
        assertEquals(1, Outbox.healthSnapshot().pending());
        int sentOld = old("sent", 8);
        int failedOld = old("failed", 8);
        int failedVeryOld = old("failed", 31);
        int pendingOld = old("pending", 31);
        Instant now = Instant.now();
        int pruned = Db.transaction(tx -> OutboxRepository.get().pruneTerminal(tx, now.minus(Duration.ofDays(7)),
                now.minus(Duration.ofDays(30))));
        assertEquals(2, pruned);
        assertTrue(find(sentOld).isEmpty() && find(failedVeryOld).isEmpty());
        assertTrue(find(failedOld).isPresent() && find(pendingOld).isPresent());
    }
}
