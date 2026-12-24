package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.monitors.model.SyntheticRunner;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Instant;

/** Synthetic runners in SQLite or PostgreSQL. */
@Singleton
public final class SqlSyntheticRunnerRepository implements SyntheticRunnerRepository {
    @Inject
    SqlSyntheticRunnerRepository() {
}

    @Override
    public SyntheticRunner upsertSeen(Handle tx, String name, String version, Instant now) {
        return tx.createQuery("""
                        INSERT INTO synthetic_runners (name, version, first_seen_at, last_seen_at) VALUES (:name, :version, :now, :now)
                        ON CONFLICT (name) DO UPDATE SET last_seen_at = excluded.last_seen_at,
                            version = CASE WHEN excluded.version = '' THEN synthetic_runners.version ELSE excluded.version END
                        RETURNING id, name, version, first_seen_at, last_seen_at""")
                .bind("name", name).bind("version", version).bind("now", now)
                .mapTo(SyntheticRunner.class).one();
    }

    @Override
    public int countOnline(Handle tx, Instant since) {
        return tx.createQuery("SELECT COUNT(*) FROM synthetic_runners WHERE last_seen_at >= :since")
                .bind("since", since).mapTo(Integer.class).one();
    }
}
