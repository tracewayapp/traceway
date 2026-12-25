package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.oncall.PageNotification;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Whom a page notified, how, and whether that arrived. */
@Repository
public class PageNotificationRepository {
    private static final String SELECT = "SELECT id, page_id, level, iteration, user_id, target_desc, method_type, status,"
            + " error_msg, scheduled_for, ack_token_hash, created_at, sent_at FROM page_notifications ";

    private final JdbcClient jdbc;

    PageNotificationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<PageNotification> findByPage(int pageId) {
        return jdbc.sql(SELECT + "WHERE page_id = :page_id ORDER BY created_at ASC, id ASC").param("page_id", pageId)
                .query(PageNotification.class).list();
    }

    /** The guard keeps a delivery without a token (a channel's) from matching a hash of nothing. */
    public Optional<PageNotification> findByAckTokenHash(String hash) {
        return jdbc.sql(SELECT + "WHERE ack_token_hash = :hash AND ack_token_hash <> ''").param("hash", hash)
                .query(PageNotification.class).optional();
    }

    public int create(PageNotification notification) {
        return Rows.insert(jdbc, "page_notifications", notification);
    }

    // The three final states only replace pending, so a cancelled row is never rewritten.
    private void finish(int id, String set, String error, Instant now) {
        var u = jdbc.sql("UPDATE page_notifications SET " + set + ", sent_at = :now WHERE id = :id AND status = 'pending'")
                .param("now", now).param("id", id);
        if (error != null) {
            u.param("error", error);
        }
        u.update();
    }

    public void markSent(int id, Instant now) {
        finish(id, "status = 'sent'", null, now);
    }

    public void markCancelled(int id, Instant now) {
        finish(id, "status = 'cancelled'", null, now);
    }

    public void markFailed(int id, String error, Instant now) {
        finish(id, "status = 'failed', error_msg = :error", error, now);
    }
}
