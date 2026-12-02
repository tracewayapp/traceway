package monitoring

import (
	"testing"
	"time"
)

// Two ClickHouse Cloud replicas behind one address answer the reporter in
// turn. Each keeps its own system.events counters, so a delta taken across
// them is the difference between two servers, not what happened since the
// last tick.
func TestReplicaBaselinesNeverSubtractAcrossReplicas(t *testing.T) {
	var b chReplicaBaselines
	now := time.Unix(1_000_000, 0)
	a := chEventCounters{insertedRows: 786_000_000}
	c := chEventCounters{insertedRows: 29_000_000}

	if _, ok := b.advance("replica-a", a, now); ok {
		t.Fatal("a replica's first reading has nothing to compare with")
	}
	now = now.Add(time.Minute)
	if _, ok := b.advance("replica-c", c, now); ok {
		t.Fatal("a replica's first reading has nothing to compare with")
	}

	// Replica c records one failed insert; afterwards the reporter keeps
	// alternating between the replicas.
	c.failedInserts = 1
	var failed, inserted uint64
	for i := 0; i < 10; i++ {
		now = now.Add(time.Minute)
		host, cur := "replica-a", &a
		if i%2 == 1 {
			host, cur = "replica-c", &c
		}
		cur.insertedRows += 240_000
		d, ok := b.advance(host, *cur, now)
		if !ok {
			t.Fatalf("tick %d: %s was read before", i, host)
		}
		if d.insertedRows != 240_000 {
			t.Fatalf("tick %d: %s reported %d inserted rows, want its own 240000", i, host, d.insertedRows)
		}
		failed += d.failedInserts
		inserted += d.insertedRows
	}
	if failed != 1 {
		t.Fatalf("one failed insert reported %d times", failed)
	}
	if inserted != 10*240_000 {
		t.Fatalf("inserted rows over the ticks = %d", inserted)
	}
}

func TestReplicaBaselinesRestartAndForget(t *testing.T) {
	var b chReplicaBaselines
	now := time.Unix(1_000_000, 0)
	b.advance("replica-a", chEventCounters{insertedRows: 500, failedInserts: 3}, now)

	// A restarted server starts its counters again from zero.
	now = now.Add(time.Minute)
	d, ok := b.advance("replica-a", chEventCounters{insertedRows: 20, failedInserts: 1}, now)
	if !ok || d.insertedRows != 20 || d.failedInserts != 1 {
		t.Fatalf("after a restart: ok=%v %+v", ok, d)
	}

	// A replica not read for longer than the TTL is forgotten; its next
	// reading is a first one again.
	now = now.Add(chReplicaBaselineTTL + time.Minute)
	b.advance("replica-b", chEventCounters{insertedRows: 7}, now)
	if _, kept := b.byHost["replica-a"]; kept {
		t.Fatal("a replica unseen for longer than the TTL is still kept")
	}
	if _, ok := b.advance("replica-a", chEventCounters{insertedRows: 40}, now); ok {
		t.Fatal("a forgotten replica's reading was compared with its old baseline")
	}
}
