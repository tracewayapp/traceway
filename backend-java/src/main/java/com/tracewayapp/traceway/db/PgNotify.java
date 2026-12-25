package com.tracewayapp.traceway.db;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * On PostgreSQL, a NOTIFY other replicas receive when
 * the transaction commits; a no-op on SQLite (single instance).
 */
@Component
public class PgNotify {
    public static final String PROJECT_CACHE_CHANNEL = "project_cache_changed";
    public static final String SDK_CONFIG_CHANNEL = "sdk_config_changed";

    private final JdbcClient jdbc;
    private final Db db;

    PgNotify(JdbcClient jdbc, Db db) {
        this.jdbc = jdbc;
        this.db = db;
    }

    public void projectCacheChanged(UUID projectId) {
        notify(PROJECT_CACHE_CHANNEL, projectId);
    }

    public void sdkConfigChanged(UUID projectId) {
        notify(SDK_CONFIG_CHANNEL, projectId);
    }

    private void notify(String channel, UUID projectId) {
        if (db.main() == null || db.mainDialect() != Dialect.POSTGRES) {
            return;
        }
        jdbc.sql("SELECT pg_notify(:channel, :payload)")
                .param("channel", channel)
                .param("payload", projectId.toString())
                .query().listOfRows();
    }
}
