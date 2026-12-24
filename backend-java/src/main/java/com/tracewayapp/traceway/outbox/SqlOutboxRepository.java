package com.tracewayapp.traceway.outbox;

import com.tracewayapp.traceway.db.Rows;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** SQLite and PostgreSQL. */
@Singleton
public final class SqlOutboxRepository implements OutboxRepository {
    private static final String SELECT = "SELECT id, kind, status, adapter_type, adapter_config, message, attempts,"
            + " next_attempt_at, claimed_at, cancel_key, page_notification_id, rule_id, project_id, channel_name, last_error,"
            + " created_at, sent_at FROM notification_outbox ";

    @Inject
    SqlOutboxRepository() {
}

    @Override
    public int enqueue(Handle tx, OutboxDelivery row) {
        return Rows.insert(tx, "notification_outbox", row);
    }

    /** Pages first, then oldest first. */
    @Override
    public List<OutboxDelivery> findDue(Handle tx, Instant now, int limit) {
        return tx.createQuery(SELECT + "WHERE status = 'pending' AND next_attempt_at <= :now"
                        + " ORDER BY CASE WHEN kind = 'page' THEN 0 ELSE 1 END, next_attempt_at ASC, id ASC LIMIT :limit")
                .bind("now", now).bind("limit", limit).mapTo(OutboxDelivery.class).list();
    }

    /** Claims one row; false when a concurrent cancel won, and then it must not be sent. */
    @Override
    public boolean markSending(Handle tx, int id, Instant now) {
        return tx.createUpdate("UPDATE notification_outbox SET status = 'sending', attempts = attempts + 1, claimed_at = :now"
                + " WHERE id = :id AND status = 'pending'").bind("now", now).bind("id", id).execute() > 0;
    }

    /** False when the row was cancelled during the send: it stays cancelled even though the send landed. */
    @Override
    public boolean markSent(Handle tx, int id, Instant now) {
        return tx.createUpdate("UPDATE notification_outbox SET status = 'sent', sent_at = :now, last_error = ''"
                + " WHERE id = :id AND status = 'sending'").bind("now", now).bind("id", id).execute() > 0;
    }

    /** Back to pending at {@code nextAttemptAt}, or terminal when it is null; false when a cancel won. */
    @Override
    public boolean markFailed(Handle tx, int id, String error, Instant nextAttemptAt, Instant now) {
        if (nextAttemptAt == null) {
            return tx.createUpdate("UPDATE notification_outbox SET status = 'failed', last_error = :error, sent_at = :now"
                    + " WHERE id = :id AND status = 'sending'").bind("error", error).bind("now", now).bind("id", id).execute() > 0;
        }
        return tx.createUpdate("UPDATE notification_outbox SET status = 'pending', last_error = :error,"
                        + " next_attempt_at = :next, claimed_at = NULL WHERE id = :id AND status = 'sending'")
                .bind("error", error).bind("next", nextAttemptAt).bind("id", id).execute() > 0;
    }

    @Override
    public List<OutboxDelivery> findCancellable(Handle tx, String cancelKey) {
        return tx.createQuery(SELECT + "WHERE cancel_key <> '' AND cancel_key = :key AND status IN ('pending', 'sending')"
                + " ORDER BY id ASC").bind("key", cancelKey).mapTo(OutboxDelivery.class).list();
    }

    @Override
    public void cancelByKey(Handle tx, String cancelKey, Instant now) {
        tx.createUpdate("UPDATE notification_outbox SET status = 'cancelled', sent_at = :now WHERE cancel_key <> ''"
                        + " AND cancel_key = :key AND status IN ('pending', 'sending')")
                .bind("now", now).bind("key", cancelKey).execute();
    }

    /** A deleted project's rule deliveries; page rows carry no project id and are cancelled by key. */
    @Override
    public void cancelByProject(Handle tx, UUID projectId, Instant now) {
        tx.createUpdate("UPDATE notification_outbox SET status = 'cancelled', sent_at = :now WHERE project_id = :project_id"
                + " AND status IN ('pending', 'sending')").bind("now", now).bind("project_id", projectId).execute();
    }

    /** Rows whose sender died become due again. Attempts are kept, so a crash loop still ends in failure. */
    @Override
    public void reclaimStaleSending(Handle tx, Instant cutoff, Instant now) {
        tx.createUpdate("UPDATE notification_outbox SET status = 'pending', next_attempt_at = :now, claimed_at = NULL"
                + " WHERE status = 'sending' AND claimed_at < :cutoff").bind("now", now).bind("cutoff", cutoff).execute();
    }

    /** The newest row of every rule, whatever its status: seeds the cooldowns at boot. */
    @Override
    public Map<Integer, Instant> lastEnqueuedPerRule(Handle tx) {
        record Enqueued(int ruleId, Instant createdAt) {}
        Map<Integer, Instant> out = new HashMap<>();
        // The max is taken here because SQLite loses the column type on an aggregate.
        for (Enqueued e : tx.createQuery("SELECT rule_id, created_at FROM notification_outbox WHERE rule_id IS NOT NULL")
                .mapTo(Enqueued.class).list()) {
            out.merge(e.ruleId, e.createdAt, (a, b) -> a.isAfter(b) ? a : b);
        }
        return out;
    }

    @Override
    public Counts countsForHealth(Handle tx) {
        return tx.createQuery("SELECT COALESCE(SUM(CASE WHEN status = 'pending' THEN 1 ELSE 0 END), 0) AS pending,"
                + " COALESCE(SUM(CASE WHEN status = 'sending' THEN 1 ELSE 0 END), 0) AS sending,"
                + " COALESCE(SUM(CASE WHEN status = 'failed' THEN 1 ELSE 0 END), 0) AS failed FROM notification_outbox")
                .mapTo(Counts.class).one();
    }

    @Override
    public Optional<OutboxDelivery> oldestPending(Handle tx) {
        return tx.createQuery(SELECT + "WHERE status = 'pending' ORDER BY next_attempt_at ASC, id ASC LIMIT 1")
                .mapTo(OutboxDelivery.class).findFirst();
    }

    /** Deletes finished rows past retention ({@code retention/outbox.go}). */
    @Override
    public int pruneTerminal(Handle tx, Instant sentCutoff, Instant failedCutoff) {
        return tx.createUpdate("DELETE FROM notification_outbox WHERE (status IN ('sent', 'cancelled') AND created_at < :sent)"
                + " OR (status = 'failed' AND created_at < :failed)").bind("sent", sentCutoff).bind("failed", failedCutoff).execute();
    }
}
