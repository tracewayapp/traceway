package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.oncall.OncallModels.PageNotification;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

/** SQLite and PostgreSQL. */
@Singleton
final class SqlPageNotificationRepository implements PageNotificationRepository {
    private static final String SELECT = "SELECT id, page_id, level, iteration, user_id, target_desc, method_type, status,"
            + " error_msg, scheduled_for, ack_token_hash, created_at, sent_at FROM page_notifications ";

    @Inject
    SqlPageNotificationRepository() {
}

    @Override
    public List<PageNotification> findByPage(Handle tx, int pageId) {
        return tx.createQuery(SELECT + "WHERE page_id = :page_id ORDER BY created_at ASC, id ASC").bind("page_id", pageId)
                .mapTo(PageNotification.class).list();
    }

    /** The guard keeps a delivery without a token (a channel's) from matching a hash of nothing. */
    @Override
    public Optional<PageNotification> findByAckTokenHash(Handle tx, String hash) {
        return tx.createQuery(SELECT + "WHERE ack_token_hash = :hash AND ack_token_hash <> ''").bind("hash", hash)
                .mapTo(PageNotification.class).findFirst();
    }

    @Override
    public int create(Handle tx, PageNotification notification) {
        return Rows.insert(tx, "page_notifications", notification);
    }

    // The three final states only replace pending, so a cancelled row is never rewritten.
    private static void finish(Handle tx, int id, String set, String error, Instant now) {
        var u = tx.createUpdate("UPDATE page_notifications SET " + set + ", sent_at = :now WHERE id = :id AND status = 'pending'")
                .bind("now", now).bind("id", id);
        if (error != null) {
            u.bind("error", error);
        }
        u.execute();
    }

    @Override
    public void markSent(Handle tx, int id, Instant now) {
        finish(tx, id, "status = 'sent'", null, now);
    }

    @Override
    public void markCancelled(Handle tx, int id, Instant now) {
        finish(tx, id, "status = 'cancelled'", null, now);
    }

    @Override
    public void markFailed(Handle tx, int id, String error, Instant now) {
        finish(tx, id, "status = 'failed', error_msg = :error", error, now);
    }
}
