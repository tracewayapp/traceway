package com.tracewayapp.traceway.db;

import org.jdbi.v3.core.Handle;

import java.util.UUID;

/**
 * {@code db.NotifyProjectCacheChanged / NotifySdkConfigChanged}: on PostgreSQL, a NOTIFY other replicas receive when
 * the transaction commits; a no-op on SQLite (single instance).
 */
public final class PgNotify {
    private PgNotify() {}

    public static final String PROJECT_CACHE_CHANNEL = "project_cache_changed";
    public static final String SDK_CONFIG_CHANNEL = "sdk_config_changed";

    public static void projectCacheChanged(Handle tx, UUID projectId) {
        notify(tx, PROJECT_CACHE_CHANNEL, projectId);
    }

    public static void sdkConfigChanged(Handle tx, UUID projectId) {
        notify(tx, SDK_CONFIG_CHANNEL, projectId);
    }

    private static void notify(Handle tx, String channel, UUID projectId) {
        if (Db.main() == null || Db.mainDialect() != Dialect.POSTGRES) {
            return;
        }
        tx.createQuery("SELECT pg_notify(:channel, :payload)")
                .bind("channel", channel)
                .bind("payload", projectId.toString())
                .mapTo(String.class)
                .findOne();
    }
}
