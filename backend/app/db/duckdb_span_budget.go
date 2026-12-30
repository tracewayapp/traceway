package db

import (
	"context"
	"fmt"
	"sync"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
)

// A span with its own trace needs up to 70 bytes in the index, plus space
// for the write that changes it.
const duckDBSpanIndexBytes = 90

func duckDBLimitMiB(memory, spans int64) int64 {
	index := spans * duckDBSpanIndexBytes / (1024 * 1024)
	return max(1, memory/2, min(index, memory*8/10))
}

var spanBudget *duckDBSpanBudget

type duckDBSpanBudget struct {
	mu                         sync.Mutex
	memoryMiB, limitMiB, spans int64
}

// ReserveDuckDBSpans accounts for concurrent batches before their appenders
// start. Counting rows on each write would put ingest behind the read pool.
func ReserveDuckDBSpans(ctx context.Context, count int64) error {
	b := spanBudget
	if b == nil {
		return nil
	}
	b.mu.Lock()
	defer b.mu.Unlock()

	spans := b.spans + count
	if need := duckDBLimitMiB(b.memoryMiB, spans); need > b.limitMiB {
		// Allow one sixteenth of memory per step so a growing database
		// changes the global setting at most five times between starts.
		raised := min(b.memoryMiB*8/10, max(need, b.limitMiB+(b.memoryMiB+15)/16))
		if _, err := TelemetryDB.ExecContext(ctx, fmt.Sprintf("SET GLOBAL memory_limit = '%dMiB'", raised)); err != nil {
			return fmt.Errorf("raise duckdb memory limit for %d spans: %w", spans, err)
		}
		b.limitMiB = raised
		config.LogfContext(ctx, "Raised DuckDB memory limit to %dMiB for the index of %d spans", raised, spans)
	}
	b.spans = spans
	return nil
}

// ReleaseDuckDBSpans keeps retention and rejected rows out of future sizing.
// Lowering a running engine's limit could strand active writes.
func ReleaseDuckDBSpans(count int64) {
	b := spanBudget
	if b == nil || count == 0 {
		return
	}
	b.mu.Lock()
	b.spans = max(0, b.spans-count)
	b.mu.Unlock()
}
