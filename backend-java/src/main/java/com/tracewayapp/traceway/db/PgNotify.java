package com.tracewayapp.traceway.db;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.UUID;

/**
 * {@code db.NotifyProjectCacheChanged / NotifySdkConfigChanged}: on PostgreSQL, a NOTIFY other replicas receive when
 * the transaction commits; a no-op on SQLite (single instance).
 */
@Singleton
public final class PgNotify {
    public static final String PROJECT_CACHE_CHANNEL = "project_cache_changed";
    public static final String SDK_CONFIG_CHANNEL = "sdk_config_changed";

    private final Db db;

    @Inject
    PgNotify(Db db) {
        this.db = db;
    }

    public void projectCacheChanged(Handle tx, UUID projectId) {
        notify(tx, PROJECT_CACHE_CHANNEL, projectId);
    }

    public void sdkConfigChanged(Handle tx, UUID projectId) {
        notify(tx, SDK_CONFIG_CHANNEL, projectId);
    }

    private void notify(Handle tx, String channel, UUID projectId) {
        if (db.main() == null || db.mainDialect() != Dialect.POSTGRES) {
            return;
        }
        tx.createQuery("SELECT pg_notify(:channel, :payload)")
                .bind("channel", channel)
                .bind("payload", projectId.toString())
                .mapTo(String.class)
                .findOne();
    }
}
