package monitoring

import "time"

// chEventCounters are the insert counters system.events keeps on one
// ClickHouse server since that server started.
type chEventCounters struct {
	insertedRows    uint64
	failedInserts   uint64
	delayedInserts  uint64
	rejectedInserts uint64
}

// chReplicaBaselines keeps the last counters read from each ClickHouse server.
// system.events is local to the server that answers the query, and a
// ClickHouse Cloud address is a load balancer in front of several replicas, so
// two ticks are often answered by different replicas. Subtracting one
// replica's counters from another's reported a replica's lifetime row count
// as one minute of inserts, and counted a single failed insert again every
// time the reporter moved to the replica that had it. A delta is only taken
// against the same server's previous reading.
type chReplicaBaselines struct {
	byHost map[string]chReplicaBaseline
}

type chReplicaBaseline struct {
	counters chEventCounters
	readAt   time.Time
}

// A server not read for this long is forgotten, so replicas that were
// replaced do not pile up.
const chReplicaBaselineTTL = time.Hour

// advance stores host's counters and returns how much they grew since that
// host was last read. ok is false on a host's first reading, which has
// nothing to compare with.
func (b *chReplicaBaselines) advance(host string, cur chEventCounters, now time.Time) (delta chEventCounters, ok bool) {
	if b.byHost == nil {
		b.byHost = map[string]chReplicaBaseline{}
	}
	for h, seen := range b.byHost {
		if now.Sub(seen.readAt) > chReplicaBaselineTTL {
			delete(b.byHost, h)
		}
	}
	prev, ok := b.byHost[host]
	b.byHost[host] = chReplicaBaseline{counters: cur, readAt: now}
	if !ok {
		return chEventCounters{}, false
	}
	return chEventCounters{
		insertedRows:    safeDelta(prev.counters.insertedRows, cur.insertedRows),
		failedInserts:   safeDelta(prev.counters.failedInserts, cur.failedInserts),
		delayedInserts:  safeDelta(prev.counters.delayedInserts, cur.delayedInserts),
		rejectedInserts: safeDelta(prev.counters.rejectedInserts, cur.rejectedInserts),
	}, true
}
