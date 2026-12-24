package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.db.Db;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.jdbi.v3.core.Handle;

/**
 * Splits the objectives among the backend instances. Every instance leases its fair share of the shards on PostgreSQL, so
 * the work spreads instead of one instance computing everything. SQLite has one instance, which owns them all.
 */
final class Shards {
    static final int COUNT = 64;
    private static final Set<Integer> ALL = IntStream.range(0, COUNT).boxed().collect(Collectors.toUnmodifiableSet());

    private final Db db;
    private final String owner = UUID.randomUUID().toString();
    private final double leaseSeconds;
    private volatile int owned;
    private volatile int instances;
    private volatile boolean stopping;

    Shards(Db db, Duration poll) {
        this.db = db;
        this.leaseSeconds = Math.max(poll.multipliedBy(3).toSeconds(), Duration.ofMinutes(5).toSeconds());
    }

    static int of(int sloId) {
        return sloId % COUNT;
    }

    int owned() {
        return owned;
    }

    /** How many instances are alive, as their leases show; 0 before the first tick. */
    int instances() {
        return instances;
    }

    /** Renews the leases of this instance, gives up what exceeds its share and takes what is free. */
    synchronized Set<Integer> claim() {
        if (stopping) {
            return Set.of();
        }
        Set<Integer> shards;
        if (db.isSqlite()) {
            shards = ALL;
            instances = 1;
        } else {
            shards = db.main().withHandle(this::claim);
        }
        owned = shards.size();
        return shards;
    }

    private Set<Integer> claim(Handle db) {
        db.createUpdate("INSERT INTO slo_workers (owner, seen_at) VALUES (:owner, now())"
                + " ON CONFLICT (owner) DO UPDATE SET seen_at = now()").bind("owner", owner).execute();
        db.createUpdate("DELETE FROM slo_workers WHERE seen_at < now() - make_interval(secs => :age)")
                .bind("age", 2 * leaseSeconds).execute();
        int alive = Math.max(1, db.createQuery("SELECT COUNT(*) FROM slo_workers"
                        + " WHERE seen_at > now() - make_interval(secs => :lease)")
                .bind("lease", leaseSeconds).mapTo(Integer.class).one());
        Set<Integer> shards = new HashSet<>(renew(db));
        int share = (COUNT + alive - 1) / alive;
        for (int shard : List.copyOf(shards)) {
            if (shards.size() <= share) {
                break;
            }
            db.createUpdate("DELETE FROM slo_shard_leases WHERE shard = :shard AND owner = :owner").bind("shard", shard)
                    .bind("owner", owner).execute();
            shards.remove(shard);
        }
        if (shards.size() < share) {
            shards.addAll(take(db, share - shards.size()));
        }
        instances = alive;
        return shards;
    }

    private List<Integer> renew(Handle db) {
        return db.createQuery("UPDATE slo_shard_leases SET expires_at = now() + make_interval(secs => :lease)"
                        + " WHERE owner = :owner RETURNING shard")
                .bind("lease", leaseSeconds).bind("owner", owner).mapTo(Integer.class).list();
    }

    private List<Integer> take(Handle db, int missing) {
        return db.createQuery("""
                        INSERT INTO slo_shard_leases (shard, owner, expires_at)
                        SELECT s, :owner, now() + make_interval(secs => :lease) FROM generate_series(0, :last) AS s
                        WHERE NOT EXISTS (SELECT 1 FROM slo_shard_leases l WHERE l.shard = s AND l.expires_at > now())
                        ORDER BY random() LIMIT :missing
                        ON CONFLICT (shard) DO UPDATE SET owner = EXCLUDED.owner, expires_at = EXCLUDED.expires_at
                            WHERE slo_shard_leases.expires_at <= now()
                        RETURNING shard""")
                .bind("owner", owner).bind("lease", leaseSeconds).bind("last", COUNT - 1).bind("missing", missing)
                .mapTo(Integer.class).list();
    }

    /** Keeps the leases through a tick that takes long. */
    void renew() {
        if (!db.isSqlite()) {
            db.main().useHandle(this::renew);
        }
    }

    /**
     * Hands the shards over before the process ends. Otherwise they stay leased until they age out, and during a deploy the
     * new instance would compute none of them and count this one as alive. Nothing is claimed after this.
     */
    void stop() {
        stopping = true;
        synchronized (this) {
            if (this.db.isSqlite()) {
                return;
            }
            this.db.main().useHandle(db -> {
                db.createUpdate("DELETE FROM slo_shard_leases WHERE owner = :owner").bind("owner", owner).execute();
                db.createUpdate("DELETE FROM slo_workers WHERE owner = :owner").bind("owner", owner).execute();
            });
            owned = 0;
        }
    }
}
