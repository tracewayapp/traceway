package com.tracewayapp.traceway.repositories.transactional;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The leases by which the backend instances on one PostgreSQL divide the objectives. SQLite has no such tables. */
@Repository
public class SloShardRepository {
    private final JdbcClient jdbc;

    public SloShardRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Notes that an instance is alive and forgets those that have not been for {@code maxAgeSeconds}. */
    public void heartbeat(String owner, double maxAgeSeconds) {
        jdbc.sql("INSERT INTO slo_workers (owner, seen_at) VALUES (:owner, now())"
                + " ON CONFLICT (owner) DO UPDATE SET seen_at = now()").param("owner", owner).update();
        jdbc.sql("DELETE FROM slo_workers WHERE seen_at < now() - make_interval(secs => :age)")
                .param("age", maxAgeSeconds).update();
    }

    public int countInstances(double seenWithinSeconds) {
        return jdbc.sql("SELECT COUNT(*) FROM slo_workers WHERE seen_at > now() - make_interval(secs => :age)")
                .param("age", seenWithinSeconds).query(Integer.class).single();
    }

    /** Extends the leases an instance has, and says which shards they are for. */
    public List<Integer> renew(String owner, double leaseSeconds) {
        return jdbc.sql("UPDATE slo_shard_leases SET expires_at = now() + make_interval(secs => :lease)"
                        + " WHERE owner = :owner RETURNING shard")
                .param("lease", leaseSeconds).param("owner", owner).query(Integer.class).list();
    }

    /** Leases up to {@code limit} of the shards below {@code shards} that nobody has. */
    public List<Integer> lease(String owner, double leaseSeconds, int shards, int limit) {
        return jdbc.sql("""
                        INSERT INTO slo_shard_leases (shard, owner, expires_at)
                        SELECT s, :owner, now() + make_interval(secs => :lease) FROM generate_series(0, :last) AS s
                        WHERE NOT EXISTS (SELECT 1 FROM slo_shard_leases l WHERE l.shard = s AND l.expires_at > now())
                        ORDER BY random() LIMIT :limit
                        ON CONFLICT (shard) DO UPDATE SET owner = EXCLUDED.owner, expires_at = EXCLUDED.expires_at
                            WHERE slo_shard_leases.expires_at <= now()
                        RETURNING shard""")
                .param("owner", owner).param("lease", leaseSeconds).param("last", shards - 1).param("limit", limit)
                .query(Integer.class).list();
    }

    public void release(String owner, int shard) {
        jdbc.sql("DELETE FROM slo_shard_leases WHERE shard = :shard AND owner = :owner").param("shard", shard)
                .param("owner", owner).update();
    }

    /** Gives up everything an instance has, as it ends. */
    public void leave(String owner) {
        jdbc.sql("DELETE FROM slo_shard_leases WHERE owner = :owner").param("owner", owner).update();
        jdbc.sql("DELETE FROM slo_workers WHERE owner = :owner").param("owner", owner).update();
    }
}
