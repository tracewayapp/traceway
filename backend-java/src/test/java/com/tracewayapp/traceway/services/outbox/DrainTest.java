package com.tracewayapp.traceway.services.outbox;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.OutboxDelivery;
import com.tracewayapp.traceway.repositories.transactional.OutboxRepository;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What becomes of a delivery: sent, retried, given up or cancelled. */
@ExtendWith(ClosesDatabases.class)
class DrainTest {
    private final List<String> sent = Collections.synchronizedList(new ArrayList<>());
    private final List<String> finished = Collections.synchronizedList(new ArrayList<>());
    private volatile Exception failure;
    private Parts parts;
    private Db db;

    @BeforeEach
    void start(@TempDir Path dir) throws Exception {
        TestServer server = new TestServer(Storage.SQLITE, dir, Map.of(), fakes -> fakes.with(OutboxSender.class, new Recorder()));
        parts = server.parts;
        db = server.db;
    }

    private final class Recorder implements OutboxSender {
        @Override
        public void send(String adapterType, RawJson adapterConfig, NotificationMessage message) throws Exception {
            sent.add(adapterType + " " + adapterConfig.text() + " " + message.subject());
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public void finished(OutboxDelivery delivery, String status, String error) {
            finished.add(status + " " + error);
        }
    }

    private int enqueue(String kind, Instant notBefore, String cancelKey) {
        return db.transaction(() -> parts.get(Outbox.class).enqueue(new Outbox.Delivery(kind, "slack", new RawJson("{\"webhookUrl\":\"x\"}"),
                NotificationMessage.of("hello", "body", "critical", "", null), notBefore, cancelKey, null,
                kind.equals(OutboxDelivery.KIND_RULE) ? 7 : null, null, "")));
    }

    private int enqueue() {
        return enqueue(OutboxDelivery.KIND_RULE, null, "");
    }

    private Optional<OutboxDelivery> find(int id) {
        return db.transaction(() -> db.main().jdbc().sql("SELECT * FROM notification_outbox WHERE id = :id").param("id", id)
                .query(OutboxDelivery.class).optional());
    }

    private OutboxDelivery row(int id) {
        return find(id).orElseThrow();
    }

    private boolean markSending(int id, Instant now) {
        return db.transaction(() -> parts.get(OutboxRepository.class).markSending(id, now));
    }

    private int due(Instant at) {
        return db.<Integer, RuntimeException>transaction(() -> parts.get(OutboxRepository.class).findDue(at, 10).size());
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
        parts.get(Drain.class).drainOnce(Instant.now());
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
            parts.get(Drain.class).drainOnce(now);
            OutboxDelivery row = row(id);
            assertEquals("pending", row.status());
            long delay = Duration.between(Instant.now(), row.nextAttemptAt()).toSeconds();
            assertTrue(Math.abs(delay - minutes * 60L) <= 60, minutes + "m, was " + delay + "s");
            now = row.nextAttemptAt().plusSeconds(1);
        }
        assertEquals(4, row(id).attempts());
        parts.get(Drain.class).drainOnce(now);
        assertEquals("failed", row(id).status());
        assertEquals("boom", row(id).lastError());
        assertEquals(List.of("failed boom"), finished);
    }

    @Test
    void aPermanentErrorIsNotRetried() {
        failure = new PermanentException("rejected");
        int id = enqueue();
        parts.get(Drain.class).drainOnce(Instant.now());
        assertEquals("failed", row(id).status());
        assertEquals(1, row(id).attempts());
        assertEquals("rejected", row(id).lastError());
    }

    @Test
    void aClaimLostToACrashIsTakenAgain() {
        int id = enqueue();
        Instant now = Instant.now();
        assertTrue(markSending(id, now));
        parts.get(Drain.class).drainOnce(now.plus(Duration.ofMinutes(1)));
        assertEquals(List.of(), sent);
        parts.get(Drain.class).drainOnce(now.plus(Duration.ofMinutes(5)).plusSeconds(1));
        assertEquals(1, sent.size());
        assertEquals("sent", row(id).status());
        assertEquals(2, row(id).attempts());
    }

    @Test
    void aCancelWinsAgainstASendInFlight() {
        Instant now = Instant.now();
        int id = enqueue(OutboxDelivery.KIND_PAGE, null, Outbox.pageCancelKey(2));
        assertTrue(markSending(id, now));
        db.transaction(() -> {
            parts.get(Outbox.class).cancelByKey(Outbox.pageCancelKey(2));
            return null;
        });
        boolean won = db.transaction(() -> parts.get(OutboxRepository.class).markSent(id, now));
        assertFalse(won);
        assertEquals("cancelled", row(id).status());
    }

    private int old(String status, int days) {
        int id = enqueue();
        Instant at = Instant.now().minus(Duration.ofDays(days));
        db.transaction(() -> db.main().jdbc().sql("UPDATE notification_outbox SET status = ?, created_at = ?, next_attempt_at = ? WHERE id = ?").params(status, at, at, id).update());
        return id;
    }

    @Test
    void prunesFinishedRowsOnly() {
        enqueue();
        assertTrue(db.transaction(() -> parts.get(OutboxRepository.class).lastEnqueuedPerRule()).containsKey(7));
        assertEquals(1, parts.get(Outbox.class).healthSnapshot().pending());
        int sentOld = old("sent", 8);
        int failedOld = old("failed", 8);
        int failedVeryOld = old("failed", 31);
        int pendingOld = old("pending", 31);
        Instant now = Instant.now();
        int pruned = db.transaction(() -> parts.get(OutboxRepository.class).pruneTerminal(now.minus(Duration.ofDays(7)),
                now.minus(Duration.ofDays(30))));
        assertEquals(2, pruned);
        assertTrue(find(sentOld).isEmpty() && find(failedVeryOld).isEmpty());
        assertTrue(find(failedOld).isPresent() && find(pendingOld).isPresent());
    }
}
