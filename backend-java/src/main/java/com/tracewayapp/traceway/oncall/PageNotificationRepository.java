package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.oncall.OncallModels.PageNotification;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

public interface PageNotificationRepository {
    static PageNotificationRepository get() {
        return Repositories.get(PageNotificationRepository.class);
    }

    List<PageNotification> findByPage(Handle tx, int pageId);

    /** The guard keeps a delivery without a token (a channel's) from matching a hash of nothing. */
    Optional<PageNotification> findByAckTokenHash(Handle tx, String hash);

    int create(Handle tx, PageNotification notification);

    void markSent(Handle tx, int id, Instant now);

    void markCancelled(Handle tx, int id, Instant now);

    void markFailed(Handle tx, int id, String error, Instant now);
}
