package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.notifications.OutboxDelivery;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Deliveries waiting to be sent, and what became of them. */
@Repository
public class OutboxRepository {
    public record Counts(int pending, int sending, int failed) {}

    private static final String SELECT = "SELECT id, kind, status, adapter_type, adapter_config, message, attempts,"
            + " next_attempt_at, claimed_at, cancel_key, page_notification_id, rule_id, project_id, channel_name, last_error,"
            + " created_at, sent_at FROM notification_outbox ";

    private final JdbcClient jdbc;

    OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public int enqueue(OutboxDelivery row) {
        return Rows.insert(jdbc, "notification_outbox", row);
    }

    /** Pages first, then oldest first. */
    public List<OutboxDelivery> findDue(Instant now, int limit) {
        return jdbc.sql(SELECT + "WHERE status = 'pending' AND next_attempt_at <= :now"
                        + " ORDER BY CASE WHEN kind = 'page' THEN 0 ELSE 1 END, next_attempt_at ASC, id ASC LIMIT :limit")
                .param("now", now).param("limit", limit).query(OutboxDelivery.class).list();
    }

    /** Claims one row; false when a concurrent cancel won, and then it must not be sent. */
    public boolean markSending(int id, Instant now) {
        return jdbc.sql("UPDATE notification_outbox SET status = 'sending', attempts = attempts + 1, claimed_at = :now"
                + " WHERE id = :id AND status = 'pending'").param("now", now).param("id", id).update() > 0;
    }

    /** False when the row was cancelled during the send: it stays cancelled even though the send landed. */
    public boolean markSent(int id, Instant now) {
        return jdbc.sql("UPDATE notification_outbox SET status = 'sent', sent_at = :now, last_error = ''"
                + " WHERE id = :id AND status = 'sending'").param("now", now).param("id", id).update() > 0;
    }

    /** Back to pending at {@code nextAttemptAt}, or terminal when it is null; false when a cancel won. */
    public boolean markFailed(int id, String error, Instant nextAttemptAt, Instant now) {
        if (nextAttemptAt == null) {
            return jdbc.sql("UPDATE notification_outbox SET status = 'failed', last_error = :error, sent_at = :now"
                    + " WHERE id = :id AND status = 'sending'")
                    .param("error", error).param("now", now).param("id", id).update() > 0;
        }
        return jdbc.sql("UPDATE notification_outbox SET status = 'pending', last_error = :error,"
                        + " next_attempt_at = :next, claimed_at = NULL WHERE id = :id AND status = 'sending'")
                .param("error", error).param("next", nextAttemptAt).param("id", id).update() > 0;
    }

    public List<OutboxDelivery> findCancellable(String cancelKey) {
        return jdbc.sql(SELECT + "WHERE cancel_key <> '' AND cancel_key = :key AND status IN ('pending', 'sending')"
                + " ORDER BY id ASC").param("key", cancelKey).query(OutboxDelivery.class).list();
    }

    public void cancelByKey(String cancelKey, Instant now) {
        jdbc.sql("UPDATE notification_outbox SET status = 'cancelled', sent_at = :now WHERE cancel_key <> ''"
                        + " AND cancel_key = :key AND status IN ('pending', 'sending')")
                .param("now", now).param("key", cancelKey).update();
    }

    /** A deleted project's rule deliveries; page rows carry no project id and are cancelled by key. */
    public void cancelByProject(UUID projectId, Instant now) {
        jdbc.sql("UPDATE notification_outbox SET status = 'cancelled', sent_at = :now WHERE project_id = :project_id"
                + " AND status IN ('pending', 'sending')").param("now", now).param("project_id", projectId).update();
    }

    /** Rows whose sender died become due again. Attempts are kept, so a crash loop still ends in failure. */
    public void reclaimStaleSending(Instant cutoff, Instant now) {
        jdbc.sql("UPDATE notification_outbox SET status = 'pending', next_attempt_at = :now, claimed_at = NULL"
                + " WHERE status = 'sending' AND claimed_at < :cutoff").param("now", now).param("cutoff", cutoff).update();
    }

    /** The newest row of every rule, whatever its status: seeds the cooldowns at boot. */
    public Map<Integer, Instant> lastEnqueuedPerRule() {
        record Enqueued(int ruleId, Instant createdAt) {}
        Map<Integer, Instant> out = new HashMap<>();
        // The max is taken here because SQLite loses the column type on an aggregate.
        for (Enqueued e : jdbc.sql("SELECT rule_id, created_at FROM notification_outbox WHERE rule_id IS NOT NULL")
                .query(Enqueued.class).list()) {
            out.merge(e.ruleId, e.createdAt, (a, b) -> a.isAfter(b) ? a : b);
        }
        return out;
    }

    public Counts countsForHealth() {
        return jdbc.sql("SELECT COALESCE(SUM(CASE WHEN status = 'pending' THEN 1 ELSE 0 END), 0) AS pending,"
                + " COALESCE(SUM(CASE WHEN status = 'sending' THEN 1 ELSE 0 END), 0) AS sending,"
                + " COALESCE(SUM(CASE WHEN status = 'failed' THEN 1 ELSE 0 END), 0) AS failed FROM notification_outbox")
                .query(Counts.class).single();
    }

    public Optional<OutboxDelivery> oldestPending() {
        return jdbc.sql(SELECT + "WHERE status = 'pending' ORDER BY next_attempt_at ASC, id ASC LIMIT 1")
                .query(OutboxDelivery.class).optional();
    }

    /** Deletes finished rows past retention. */
    public int pruneTerminal(Instant sentCutoff, Instant failedCutoff) {
        return jdbc.sql("DELETE FROM notification_outbox WHERE (status IN ('sent', 'cancelled') AND created_at < :sent)"
                + " OR (status = 'failed' AND created_at < :failed)")
                .param("sent", sentCutoff).param("failed", failedCutoff).update();
    }
}
