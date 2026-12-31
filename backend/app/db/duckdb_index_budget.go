package db

import (
	"context"
	"fmt"
	"sync"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
)

const (
	// A span with its own trace needs up to 70 bytes in the index,
	// plus space for the write that changes it.
	duckDBSpanIndexBytes = 90
	// Deleting 1.6 million recording reasons needed more than 325 MiB
	// for two composite indexes. Allow 128 bytes per entry during pruning.
	duckDBRetentionIndexBytes = 128
)

func duckDBLimitMiB(memoryMiB, indexBytes int64) int64 {
	return max(1, memoryMiB/2, min(indexBytes>>20, memoryMiB*8/10))
}

var indexBudget *duckDBIndexBudget

// HoldIndexBudget saves the automatic DuckDB memory budget so a test can put
// the previous one back with the database globals.
func HoldIndexBudget() func() {
	previous := indexBudget
	return func() { indexBudget = previous }
}

type duckDBIndexBudget struct {
	mu                         sync.Mutex
	memoryMiB, limitMiB, spans int64
	otherIndexBytes            int64
}

// ReserveDuckDBSpans accounts for concurrent batches before their appenders
// start. Counting rows on each write would put ingest behind the read pool.
func ReserveDuckDBSpans(ctx context.Context, count int64) error {
	b := indexBudget
	if b == nil {
		return nil
	}
	b.mu.Lock()
	defer b.mu.Unlock()

	spans := b.spans + count
	if err := b.grow(ctx, spans); err != nil {
		return err
	}
	b.spans = spans
	return nil
}

// ReleaseDuckDBSpans keeps retention and rejected rows out of future sizing.
// Lowering a running engine's limit could strand active writes.
func ReleaseDuckDBSpans(count int64) {
	b := indexBudget
	if b == nil || count == 0 {
		return
	}
	b.mu.Lock()
	b.spans = max(0, b.spans-count)
	b.mu.Unlock()
}

// PrepareDuckDBRetention budgets for the indexes dirtied by bulk deletes.
// Count the other tables after migration and before each pass so upserts and
// expired rows need no bookkeeping on the write path.
func PrepareDuckDBRetention(ctx context.Context) error {
	b := indexBudget
	if b == nil {
		return nil
	}
	var entries int64
	err := TelemetryDB.QueryRowContext(ctx, `
		SELECT (SELECT count(*) FROM sessions)
		     + (SELECT count(*) FROM profiling_stacks)
		     + (SELECT count(*) FROM slo_buckets)
		     + (SELECT count(*) FROM session_recording_reasons) * 2`).Scan(&entries)
	if err != nil {
		return fmt.Errorf("count indexed rows before DuckDB retention: %w", err)
	}

	b.mu.Lock()
	defer b.mu.Unlock()
	// Other indexes can stay resident until a checkpoint. Include the
	// latest estimate when reserving spans between retention passes.
	b.otherIndexBytes = entries * duckDBRetentionIndexBytes
	return b.grow(ctx, b.spans)
}

func (b *duckDBIndexBudget) grow(ctx context.Context, spans int64) error {
	indexBytes := spans*duckDBSpanIndexBytes + b.otherIndexBytes
	need := duckDBLimitMiB(b.memoryMiB, indexBytes)
	if need <= b.limitMiB {
		return nil
	}
	// Allow one sixteenth of memory per step so a growing database
	// changes the global setting at most five times between starts.
	raised := min(b.memoryMiB*8/10, max(need, b.limitMiB+(b.memoryMiB+15)/16))
	if _, err := TelemetryDB.ExecContext(ctx, fmt.Sprintf("SET GLOBAL memory_limit = '%dMiB'", raised)); err != nil {
		return fmt.Errorf("raise DuckDB memory limit to %dMiB for indexes: %w", raised, err)
	}
	b.limitMiB = raised
	config.LogfContext(ctx, "Raised DuckDB memory limit to %dMiB for an estimated %dMiB of indexes", raised, indexBytes>>20)
	return nil
}
