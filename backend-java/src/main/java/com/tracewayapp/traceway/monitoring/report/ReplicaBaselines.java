package com.tracewayapp.traceway.monitoring.report;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The insert counters last read from each ClickHouse server. They are local to the server that answers, and an address may be
 * a load balancer in front of several replicas, so a delta is only taken against the same server's previous reading:
 * subtracting one replica's counters from another's would report a lifetime of inserts as one minute of them.
 */
final class ReplicaBaselines {
    /** A server not read for this long is forgotten, so replaced replicas do not pile up. */
    private static final Duration TTL = Duration.ofHours(1);

    record Counters(double insertedRows, double failedInserts, double delayedInserts, double rejectedInserts) {
        Counters since(Counters before) {
            return new Counters(Totals.added(before.insertedRows, insertedRows), Totals.added(before.failedInserts, failedInserts),
                    Totals.added(before.delayedInserts, delayedInserts), Totals.added(before.rejectedInserts, rejectedInserts));
        }
    }

    private record Reading(Counters counters, Instant at) {}

    private final Map<String, Reading> byHost = new HashMap<>();

    /** How much the host's counters grew since it was last read; empty on its first reading. */
    Optional<Counters> advance(String host, Counters now, Instant at) {
        byHost.values().removeIf(seen -> Duration.between(seen.at(), at).compareTo(TTL) > 0);
        Reading before = byHost.put(host, new Reading(now, at));
        return before == null ? Optional.empty() : Optional.of(now.since(before.counters()));
    }
}
