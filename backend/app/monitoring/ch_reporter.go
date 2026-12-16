//go:build telemetry_ch

package monitoring

import (
	"context"
	"errors"
	"fmt"
	"math"
	"net"
	"strings"
	"sync"
	"time"

	"github.com/ClickHouse/clickhouse-go/v2/lib/driver"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

const reportInterval = 60 * time.Second

var telemetryTables = []string{
	"traces",
	"log_records",
	"metric_points",
	"metric_histograms",
	"spans_v2",
	"exceptions_v2",
	"endpoints_v2",
	"tasks_v2",
	"ai_traces_v2",
	// Backfill retains the legacy tables; their parts still consume capacity.
	"spans",
	"exception_stack_traces",
	"endpoints",
	"tasks",
	"ai_traces",
}

const transientReportInterval = 10 * time.Minute

var (
	transientReportMu   sync.Mutex
	lastTransientReport time.Time
)

func transientCHError(err error) bool {
	if err == nil {
		return false
	}
	if chdb.IsConnError(err) {
		return true
	}
	if errors.Is(err, context.DeadlineExceeded) || errors.Is(err, context.Canceled) {
		return true
	}
	var netErr net.Error
	if errors.As(err, &netErr) && netErr.Timeout() {
		return true
	}
	return strings.Contains(strings.ToLower(err.Error()), "i/o timeout")
}

func withRetry(fn func() error) error {
	return chdb.RetryOnConn(2, transientCHError, fn)
}

func captureMonitoringErr(err error) {
	if transientCHError(err) {
		transientReportMu.Lock()
		report := time.Since(lastTransientReport) >= transientReportInterval
		if report {
			lastTransientReport = time.Now()
		}
		transientReportMu.Unlock()
		if !report {
			return
		}
	}
	traceway.CaptureException(err)
}

func StartClickHouseReporter(ctx context.Context) {
	go func() {
		defer traceway.Recover()

		ticker := time.NewTicker(reportInterval)
		defer ticker.Stop()

		baselines := &chReplicaBaselines{}

		// Fire once immediately so we don't wait 60s for the first data point.
		reportOnce(ctx, baselines)

		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				reportOnce(ctx, baselines)
			}
		}
	}()
}

func reportOnce(ctx context.Context, b *chReplicaBaselines) {
	// Bound each tick so a stuck CH doesn't wedge the reporter forever.
	qCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()

	reportPoolStats()
	reportPartsByTable(qCtx)
	reportMaxPartsPerPartition(qCtx)
	reportMergesRunning(qCtx)
	reportRunningQueries(qCtx)
	reportEventDeltas(qCtx, b)
	reportDiskUsage(qCtx)
	reportServerMemory(qCtx)
}

func reportPoolStats() {
	stats := chdb.Conn.Stats()
	traceway.CaptureMetric("traceway.ch.pool.open", float64(stats.Open))
	traceway.CaptureMetric("traceway.ch.pool.idle", float64(stats.Idle))
}

func reportPartsByTable(ctx context.Context) {
	for _, table := range telemetryTables {
		var parts uint64
		var rows uint64
		err := withRetry(func() error {
			return chdb.Conn.QueryRow(
				ctx,
				"SELECT coalesce(count(), 0), coalesce(sum(rows), 0) FROM system.parts WHERE database = currentDatabase() AND table = ? AND active",
				table,
			).Scan(&parts, &rows)
		})
		if err != nil {
			captureMonitoringErr(fmt.Errorf("monitoring: system.parts query for %q failed: %w", table, err))
			continue
		}
		tags := map[string]string{"table": table}
		traceway.CaptureMetricWithTags("traceway.ch.parts.active", float64(parts), tags)
		traceway.CaptureMetricWithTags("traceway.ch.parts.rows", float64(rows), tags)
	}
}

func reportMaxPartsPerPartition(ctx context.Context) {
	var rows driver.Rows
	err := withRetry(func() error {
		var e error
		rows, e = chdb.Conn.Query(
			ctx,
			"SELECT table, max(parts) FROM (SELECT table, partition, count() AS parts FROM system.parts WHERE database = currentDatabase() AND active GROUP BY table, partition) GROUP BY table",
		)
		return e
	})
	if err != nil {
		captureMonitoringErr(fmt.Errorf("monitoring: system.parts per-partition query failed: %w", err))
		return
	}
	defer rows.Close()

	for rows.Next() {
		var table string
		var maxParts uint64
		if err := rows.Scan(&table, &maxParts); err != nil {
			captureMonitoringErr(fmt.Errorf("monitoring: system.parts per-partition scan failed: %w", err))
			return
		}
		traceway.CaptureMetricWithTags("traceway.ch.parts.max_per_partition", float64(maxParts), map[string]string{"table": table})
	}
	if err := rows.Err(); err != nil {
		captureMonitoringErr(fmt.Errorf("monitoring: system.parts per-partition rows failed: %w", err))
	}
}

func reportMergesRunning(ctx context.Context) {
	var merges uint64
	err := withRetry(func() error {
		return chdb.Conn.QueryRow(
			ctx,
			"SELECT coalesce(count(), 0) FROM system.merges WHERE database = currentDatabase()",
		).Scan(&merges)
	})
	if err != nil {
		captureMonitoringErr(fmt.Errorf("monitoring: system.merges query failed: %w", err))
		return
	}
	traceway.CaptureMetric("traceway.ch.merges.running", float64(merges))
}

type runningQueries struct {
	count      uint64
	longestSec float64
	memory     int64
}

// reportRunningQueries samples what ClickHouse is busy with. When every insert
// slows down at once, the insert and merge counters only show that it happened;
// a long read running at the same moment, and its memory, show why.
func reportRunningQueries(ctx context.Context) {
	byKind, err := readRunningQueries(ctx)
	if err != nil {
		captureMonitoringErr(fmt.Errorf("monitoring: system.processes query failed: %w", err))
		return
	}
	for kind, q := range byKind {
		tags := map[string]string{"kind": kind}
		traceway.CaptureMetricWithTags("traceway.ch.queries.running", float64(q.count), tags)
		traceway.CaptureMetricWithTags("traceway.ch.queries.longest_sec", q.longestSec, tags)
		traceway.CaptureMetricWithTags("traceway.ch.queries.memory_bytes", float64(q.memory), tags)
	}
}

// readRunningQueries reports both kinds every time, zero when idle, so a chart
// of them has no gaps.
func readRunningQueries(ctx context.Context) (map[string]runningQueries, error) {
	byKind := map[string]runningQueries{"insert": {}, "read": {}}
	err := withRetry(func() error {
		rows, err := chdb.Conn.Query(ctx,
			`SELECT if(match(query, '(?i)^\\s*insert'), 'insert', 'read') AS kind, count(), max(elapsed), sum(memory_usage)
			FROM system.processes WHERE current_database = currentDatabase() AND query_id != queryID() GROUP BY kind`)
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			var kind string
			var q runningQueries
			if err := rows.Scan(&kind, &q.count, &q.longestSec, &q.memory); err != nil {
				return err
			}
			byKind[kind] = q
		}
		return rows.Err()
	})
	return byKind, err
}

func reportEventDeltas(ctx context.Context, b *chReplicaBaselines) {
	host, cur, err := readEventCounters(ctx)
	if err != nil {
		captureMonitoringErr(fmt.Errorf("monitoring: system.events query failed: %w", err))
		return
	}
	// A server's first reading has no baseline: the "delta" would be its
	// lifetime counter.
	delta, ok := b.advance(host, cur, time.Now())
	if !ok {
		return
	}
	traceway.CaptureMetric("traceway.ch.inserted_rows.delta", float64(delta.insertedRows))
	traceway.CaptureMetric("traceway.ch.failed_inserts.delta", float64(delta.failedInserts))
	traceway.CaptureMetric("traceway.ch.delayed_inserts.delta", float64(delta.delayedInserts))
	traceway.CaptureMetric("traceway.ch.rejected_inserts.delta", float64(delta.rejectedInserts))
}

// readEventCounters reads every counter in one query, so all of them and the
// host name come from the same server even behind a load balancer.
func readEventCounters(ctx context.Context) (string, chEventCounters, error) {
	var host string
	var c chEventCounters
	err := withRetry(func() error {
		return chdb.Conn.QueryRow(ctx,
			`SELECT hostName() AS host,
				sumIf(value, event = 'InsertedRows'),
				sumIf(value, event = 'FailedInsertQuery'),
				sumIf(value, event = 'DelayedInserts'),
				sumIf(value, event = 'RejectedInserts')
			FROM system.events GROUP BY host`,
		).Scan(&host, &c.insertedRows, &c.failedInserts, &c.delayedInserts, &c.rejectedInserts)
	})
	return host, c, err
}

func reportDiskUsage(ctx context.Context) {
	var rows driver.Rows
	err := withRetry(func() error {
		var e error
		rows, e = chdb.Conn.Query(ctx, "SELECT hostName(), name, free_space, total_space FROM system.disks")
		return e
	})
	if err != nil {
		captureMonitoringErr(fmt.Errorf("monitoring: system.disks query failed: %w", err))
		return
	}
	defer rows.Close()

	for rows.Next() {
		var host, name string
		var free, total uint64
		if err := rows.Scan(&host, &name, &free, &total); err != nil {
			captureMonitoringErr(fmt.Errorf("monitoring: system.disks scan failed: %w", err))
			return
		}
		if !reportableDisk(name, total) {
			continue
		}
		// Behind a load balancer (ClickHouse Cloud) each tick reaches one
		// replica, each with its own local disk: without the replica tag their
		// readings interleave in one series.
		tags := map[string]string{"disk": name, "replica": host}
		traceway.CaptureMetricWithTags("traceway.ch.disk.free_bytes", float64(free), tags)
		traceway.CaptureMetricWithTags("traceway.ch.disk.total_bytes", float64(total), tags)
		traceway.CaptureMetricWithTags("traceway.ch.disk.used_pcnt", float64(total-free)/float64(total)*100, tags)
	}
	if err := rows.Err(); err != nil {
		captureMonitoringErr(fmt.Errorf("monitoring: system.disks rows failed: %w", err))
	}
}

// reportableDisk skips disks that cannot fill up: object storage reports
// math.MaxUint64 as its size, and ClickHouse creates a short-lived
// __tmp_internal_* disk per spilling query, which would mint a series each.
func reportableDisk(name string, total uint64) bool {
	if total == 0 || total == math.MaxUint64 {
		return false
	}
	return !strings.HasPrefix(name, "__tmp_internal_")
}

func reportServerMemory(ctx context.Context) {
	var tracking int64
	err := withRetry(func() error {
		return chdb.Conn.QueryRow(
			ctx,
			"SELECT coalesce(sum(value), 0) FROM system.metrics WHERE metric = 'MemoryTracking'",
		).Scan(&tracking)
	})
	if err != nil {
		captureMonitoringErr(fmt.Errorf("monitoring: system.metrics MemoryTracking failed: %w", err))
	} else {
		traceway.CaptureMetric("traceway.ch.memory.tracking_bytes", float64(tracking))
	}

	var available float64
	err = withRetry(func() error {
		return chdb.Conn.QueryRow(
			ctx,
			"SELECT coalesce(sum(value), 0) FROM system.asynchronous_metrics WHERE metric = 'OSMemoryAvailable'",
		).Scan(&available)
	})
	if err != nil {
		captureMonitoringErr(fmt.Errorf("monitoring: system.asynchronous_metrics OSMemoryAvailable failed: %w", err))
		return
	}
	if available > 0 {
		traceway.CaptureMetric("traceway.ch.memory.os_available_bytes", available)
	}
}
