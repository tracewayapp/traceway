package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Log;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

import java.sql.Connection;
import java.sql.Statement;
import java.util.function.Consumer;

/**
 * A PostgreSQL LISTEN loop ({@code pq.Listener}): calls {@code onNotify} with each payload of {@code channel}, and
 * {@code onReconnect} after the connection was lost (notifications may have been missed, so caches reload).
 */
@Singleton
public final class PgListener {
    private final Db db;

    @Inject
    PgListener(Db db) {
        this.db = db;
    }

    public Thread start(String channel, Consumer<String> onNotify, Runnable onReconnect) {
        return Thread.ofVirtual().name("pg-listen-" + channel).start(() -> {
            boolean first = true;
            while (!Thread.currentThread().isInterrupted()) {
                try (Connection conn = db.main().dataSource().getConnection()) {
                    conn.setAutoCommit(true);
                    try (Statement st = conn.createStatement()) {
                        st.execute("LISTEN " + channel);
                    }
                    if (!first) {
                        onReconnect.run();
                    }
                    first = false;
                    PGConnection pg = conn.unwrap(PGConnection.class);
                    while (!Thread.currentThread().isInterrupted()) {
                        PGNotification[] batch = pg.getNotifications(10_000);
                        if (batch == null) {
                            continue;
                        }
                        for (PGNotification n : batch) {
                            try {
                                onNotify.accept(n.getParameter());
                            } catch (RuntimeException e) {
                                Log.error("handling " + channel + " notification", e);
                            }
                        }
                    }
                } catch (Exception e) {
                    if (Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    Log.logf("WARNING: %s listener: %s", channel, e.getMessage());
                    first = false;
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
        });
    }
}
