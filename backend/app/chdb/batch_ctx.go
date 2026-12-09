//go:build telemetry_ch

package chdb

import (
	"context"
	"os"
	"strconv"
	"sync"

	"github.com/ClickHouse/clickhouse-go/v2"
)

// BatchCtx is the canonical context for clickhouse-go PrepareBatch calls. The
// caller's context only lends its trace: an insert is never cancelled with the
// request.
//
// With async inserts on, ClickHouse buffers concurrent inserts into the same
// table and writes them together, so a burst of small requests makes a few
// parts instead of one part per request (about 2,000 tiny OTLP exports in two
// seconds are enough to take a daily partition past ClickHouse's
// parts_to_delay_insert, and then every insert on every table slows down).
// wait_for_async_insert keeps the old contract: Send returns only once the rows
// are written, and a failed flush is returned to every insert in it.
//
// The settings go in through WithSettings because clickhouse-go applies
// WithAsync only to Exec, never to PrepareBatch.
func BatchCtx(ctx context.Context) context.Context {
	return CancellableBatchCtx(context.WithoutCancel(ctx))
}

// CancellableBatchCtx preserves the deadline of an independently budgeted write.
// It adds the same async insert settings as BatchCtx.
func CancellableBatchCtx(ctx context.Context) context.Context {
	if !asyncInsertEnabled() {
		return ctx
	}
	return clickhouse.Context(ctx, clickhouse.WithSettings(clickhouse.Settings{
		"async_insert":          1,
		"wait_for_async_insert": 1,
		// One flush holds many requests' rows, and ClickHouse checks
		// max_partitions_per_insert_block against the whole flush, so one
		// request's rows could fail every other request in it. SendBatch
		// applies the limit to each insert instead (see Partition).
		"throw_on_max_partitions_per_insert_block": 0,
		// ClickHouse Cloud waits up to 1 s before it flushes a batch (200 ms
		// elsewhere), and under a burst the adaptive timeout climbs to that
		// maximum while every waiting insert holds a pool connection, so a
		// burst of tiny exports queued at the ingest gate. This is the older
		// name, which every release with async inserts accepts; since 24.2 it
		// is an alias of async_insert_busy_timeout_max_ms.
		"async_insert_busy_timeout_ms": 200,
	}))
}

// CH_ASYNC_INSERT=1 or 0 overrides AsyncInsertDefault. It is read on first use,
// not at package init: godotenv.Load() runs inside run(), after package-level
// vars initialize, so an eager read ignored a value set in a .env file.
func asyncInsertFromEnv() bool {
	if on, err := strconv.ParseBool(os.Getenv("CH_ASYNC_INSERT")); err == nil {
		return on
	}
	return AsyncInsertDefault
}

var asyncInsertEnabled = sync.OnceValue(asyncInsertFromEnv)
