package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.repositories.transactional.SloShardRepository;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Splits the objectives among the backend instances. Every instance leases its fair share of the shards on PostgreSQL, so
 * the work spreads instead of one instance computing everything. SQLite has one instance, which owns them all.
 */
final class Shards {
    static final int COUNT = 64;
    private static final Set<Integer> ALL = IntStream.range(0, COUNT).boxed().collect(Collectors.toUnmodifiableSet());

    private final SloShardRepository sloShardRepository;
    private final Db db;
    private final String owner = UUID.randomUUID().toString();
    private final double leaseSeconds;
    private volatile int owned;
    private volatile int instances;
    private volatile boolean stopping;

    Shards(SloShardRepository sloShardRepository, Db db, Duration poll) {
        this.sloShardRepository = sloShardRepository;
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
            shards = db.transaction(this::claimLeases);
        }
        owned = shards.size();
        return shards;
    }

    private Set<Integer> claimLeases() {
        sloShardRepository.heartbeat(owner, 2 * leaseSeconds);
        int alive = Math.max(1, sloShardRepository.countInstances(leaseSeconds));
        Set<Integer> shards = new HashSet<>(sloShardRepository.renew(owner, leaseSeconds));
        int share = (COUNT + alive - 1) / alive;
        for (int shard : List.copyOf(shards)) {
            if (shards.size() <= share) {
                break;
            }
            sloShardRepository.release(owner, shard);
            shards.remove(shard);
        }
        if (shards.size() < share) {
            shards.addAll(sloShardRepository.lease(owner, leaseSeconds, COUNT, share - shards.size()));
        }
        instances = alive;
        return shards;
    }

    /** Keeps the leases through a tick that takes long. */
    void renew() {
        if (!db.isSqlite()) {
            sloShardRepository.renew(owner, leaseSeconds);
        }
    }

    /**
     * Hands the shards over before the process ends. Otherwise they stay leased until they age out, and during a deploy the
     * new instance would compute none of them and count this one as alive. Nothing is claimed after this.
     */
    void stop() {
        stopping = true;
        synchronized (this) {
            if (db.isSqlite()) {
                return;
            }
            sloShardRepository.leave(owner);
            owned = 0;
        }
    }
}
