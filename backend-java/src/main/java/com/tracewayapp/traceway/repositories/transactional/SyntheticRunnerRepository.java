package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.models.synthetics.SyntheticRunner;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Synthetic runners in SQLite or PostgreSQL. */
@Repository
public class SyntheticRunnerRepository {
    private final JdbcClient jdbc;

    SyntheticRunnerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Registers a runner on first contact, refreshes its row afterwards. An empty version keeps the stored one. */
    public SyntheticRunner upsertSeen(String name, String version, Instant now) {
        return jdbc.sql("""
                        INSERT INTO synthetic_runners (name, version, first_seen_at, last_seen_at)
                        VALUES (:name, :version, :now, :now)
                        ON CONFLICT (name) DO UPDATE SET last_seen_at = excluded.last_seen_at,
                            version = CASE WHEN excluded.version = '' THEN synthetic_runners.version ELSE excluded.version END
                        RETURNING id, name, version, first_seen_at, last_seen_at""")
                .param("name", name).param("version", version).param("now", now)
                .query(SyntheticRunner.class).single();
    }

    public int countOnline(Instant since) {
        return jdbc.sql("SELECT COUNT(*) FROM synthetic_runners WHERE last_seen_at >= :since")
                .param("since", since).query(Integer.class).single();
    }
}
