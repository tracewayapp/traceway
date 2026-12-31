package retention

import (
	"context"
	"fmt"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

var telemetryRetentionTargets = []struct {
	table  string
	column string
}{
	{"endpoints_v2", "recorded_at"},
	{"tasks_v2", "recorded_at"},
	{"exceptions_v2", "recorded_at"},
	{"spans_v2", "recorded_at"},
	{"ai_traces_v2", "recorded_at"},
	// The tables V2 replaced. They hold history until the move-over script has run and they are dropped.
	{"endpoints", "recorded_at"},
	{"tasks", "recorded_at"},
	{"exception_stack_traces", "recorded_at"},
	{"spans", "recorded_at"},
	{"metric_points", "recorded_at"},
	{"metric_histograms", "recorded_at"},
	{"metric_exemplars", "recorded_at"},
	{"session_recordings", "recorded_at"},
	{"fired_notifications", "fired_at"},
	{"check_results", "recorded_at"},
	{"ai_traces", "recorded_at"},
	{"log_records", "timestamp"},
	{"sessions", "started_at"},
	{"profiling_samples", "start_time"},
	{"profiles", "recorded_at"},
	{"profiling_stacks", "last_seen"},
}

// TelemetryTimeColumns maps each pruned telemetry table to its retention time
// column, which is also the column the migrations package's index guard
// expects project-leading indexes to reach.
func TelemetryTimeColumns() map[string]string {
	columns := make(map[string]string, len(telemetryRetentionTargets))
	for _, tgt := range telemetryRetentionTargets {
		columns[tgt.table] = tgt.column
	}
	return columns
}

func startSQLiteRetention(ctx context.Context, days int, source string) <-chan struct{} {
	done := make(chan struct{})
	if !db.IsSQLite() {
		close(done)
		return done
	}
	needsIndex := db.IsDuckDBTelemetry() && db.TelemetryDB != nil
	repairIndex := func(ctx context.Context) {
		if !needsIndex {
			return
		}
		if err := ensureDuckDBSpansIndex(ctx, db.TelemetryDB); err != nil {
			traceway.CaptureExceptionContext(ctx, err)
			return
		}
		needsIndex = false
	}
	repairIndex(ctx)
	if days == 0 {
		config.Logf("Telemetry retention disabled (%s=0)", source)
		// Folding histogram minute rows into hour rows is not retention: without it every read of
		// a long range merges minute rows for as long as the data is kept, which is forever here.
		go func() {
			defer close(done)
			defer traceway.Recover()
			compact := func() {
				if ctx.Err() != nil {
					return
				}
				traceway.RunTask(ctx, "retention.histograms", func(ctx context.Context) {
					compactHistograms(ctx)
					reclaimTelemetryDisk(ctx)
				})
			}
			compact()
			ticker := time.NewTicker(tickInterval)
			defer ticker.Stop()
			for {
				select {
				case <-ctx.Done():
					return
				case <-ticker.C:
					repairIndex(ctx)
					compact()
				}
			}
		}()
		return done
	}

	config.Logf("Starting telemetry retention worker (TTL: %d days, interval: %s, via %s)", days, tickInterval, source)

	go func() {
		defer close(done)
		defer traceway.Recover()

		runSQLiteRetention(ctx, days)

		ticker := time.NewTicker(tickInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				runSQLiteRetention(ctx, days)
			}
		}
	}()
	return done
}

func runSQLiteRetention(ctx context.Context, days int) {
	traceway.RunTask(ctx, "retention.telemetry", func(ctx context.Context) {
		start := time.Now()
		pruneTelemetry(ctx, days)
		if ctx.Err() == nil {
			// benchmarks/loadgen waits for this line to know that a pass is over.
			config.LogfContext(ctx, "Telemetry retention pass finished in %s", time.Since(start).Round(time.Millisecond))
		}
	})
}

func pruneTelemetry(ctx context.Context, days int) {
	cutoff := time.Now().UTC().AddDate(0, 0, -days).Format(time.RFC3339Nano)

	if db.TelemetryDB != nil {
		if err := db.PrepareDuckDBRetention(ctx); err != nil {
			if ctx.Err() == nil {
				traceway.CaptureExceptionContext(ctx, err)
			}
			return
		}
		for _, tgt := range telemetryRetentionTargets {
			if ctx.Err() != nil {
				return
			}
			if tgt.table == shared.SpansTable && db.IsDuckDBTelemetry() {
				if err := pruneDuckDBSpans(ctx, cutoff); err != nil {
					traceway.CaptureExceptionContext(ctx, fmt.Errorf("retention: prune telemetry.%s: %w", tgt.table, err))
				}
				continue
			}
			query := fmt.Sprintf("DELETE FROM %s WHERE %s < ?", tgt.table, tgt.column)
			if _, err := shared.Traced(ctx, db.TelemetryDB).Exec(query, cutoff); err != nil {
				traceway.CaptureExceptionContext(ctx, fmt.Errorf("retention: delete from telemetry.%s failed: %w", tgt.table, err))
			}
		}
		if _, err := db.TelemetryDB.ExecContext(ctx, "DELETE FROM session_recording_reasons WHERE fired_at < ?", time.Now().UTC().AddDate(0, 0, -days).UnixMilli()); err != nil {
			traceway.CaptureExceptionContext(ctx, fmt.Errorf("retention: recording reasons: %w", err))
		}
		compactHistograms(ctx)
		reclaimTelemetryDisk(ctx)
	}
}

func reclaimTelemetryDisk(ctx context.Context) {
	if ctx.Err() != nil {
		return
	}
	if db.IsDuckDBTelemetry() {
		if err := checkpointDuckDBFile(ctx, db.TelemetryDB, "CHECKPOINT"); err != nil {
			traceway.CaptureExceptionContext(ctx, fmt.Errorf("retention: telemetry maintenance %q failed: %w", "CHECKPOINT", err))
		}
		return
	}
	freeTelemetryPages(ctx)
	for _, stmt := range []string{
		"PRAGMA optimize",
		"PRAGMA wal_checkpoint(TRUNCATE)",
	} {
		if ctx.Err() != nil {
			return
		}
		if _, err := db.TelemetryDB.ExecContext(ctx, stmt); err != nil {
			traceway.CaptureExceptionContext(ctx, fmt.Errorf("retention: telemetry maintenance %q failed: %w", stmt, err))
		}
	}
}

const (
	vacuumPagesPerWrite = 1000
	// A writer waiting for the lock sleeps up to 100ms between tries, so a
	// shorter pause could keep ingest out until its busy timeout.
	vacuumPause = 150 * time.Millisecond
)

// freeTelemetryPages moves the pages that deletes left unused out of the SQLite
// file, a few megabytes per write transaction so ingest can write in between. The
// file itself shrinks at the next checkpoint. It frees nothing in a file that was
// created without auto-vacuum.
func freeTelemetryPages(ctx context.Context) {
	ctx, span := traceway.StartSpan(ctx, "incremental_vacuum")
	defer span.End()
	ctx = traceway.WithoutStatementSpans(ctx)

	for {
		freed, err := vacuumPages(ctx)
		if err != nil {
			if ctx.Err() == nil {
				traceway.CaptureExceptionContext(ctx, fmt.Errorf("retention: telemetry incremental_vacuum failed: %w", err))
			}
			return
		}
		if freed < vacuumPagesPerWrite {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(vacuumPause):
		}
	}
}

// vacuumPages frees up to vacuumPagesPerWrite pages and returns how many it freed.
// The pragma frees one page per result row, so it has to be read to the end; Exec
// would stop after the first.
func vacuumPages(ctx context.Context) (int, error) {
	rows, err := db.TelemetryDB.QueryContext(ctx, fmt.Sprintf("PRAGMA incremental_vacuum(%d)", vacuumPagesPerWrite))
	if err != nil {
		return 0, err
	}
	defer rows.Close()
	freed := 0
	for rows.Next() {
		freed++
	}
	return freed, rows.Err()
}

// histogramMinuteWindow is how long histogram rows stay at minute grain before the
// hourly pass folds them into one row per cell per hour.
const histogramMinuteWindow = 6 * time.Hour

func compactHistograms(ctx context.Context) {
	if _, err := telemetry.MetricHistogramRepository.Compact(ctx, time.Now().UTC().Add(-histogramMinuteWindow)); err != nil {
		traceway.CaptureExceptionContext(ctx, fmt.Errorf("retention: metric_histograms compaction failed: %w", err))
	}
}
