package retention

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"sync/atomic"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

const (
	// DuckDB gives space back one whole row group at a time.
	duckDBRowGroupRows = 122880
	spansReclaimShare  = 0.02

	dropSpansIndex   = "DROP INDEX IF EXISTS idx_spans_v2_trace_key"
	createSpansIndex = "CREATE INDEX IF NOT EXISTS idx_spans_v2_trace_key ON " + shared.SpansTable + " (trace_key)"
)

type duckDBExecer interface {
	ExecContext(ctx context.Context, query string, args ...any) (sql.Result, error)
}

// An unsuccessful merge can leave more than a row group of dead rows
// scattered among live ones. Give DuckDB new rows to work with before
// pausing the entire database for the same layout again.
type stalledSpanCompaction struct {
	database *sql.DB
	stored   int64
	dead     int64
}

var stalledCompaction atomic.Pointer[stalledSpanCompaction]

func (s *stalledSpanCompaction) unchanged(stored, dead int64) bool {
	return s != nil && s.database == db.TelemetryDB &&
		stored >= s.stored && stored-s.stored < duckDBRowGroupRows &&
		dead >= s.dead && dead-s.dead < duckDBRowGroupRows
}

func pruneDuckDBSpans(ctx context.Context, cutoff string) error {
	var stored, live, expired int64
	var metadataAtEnd bool
	// estimated_size still counts deleted rows.
	if err := db.TelemetryDB.QueryRowContext(ctx, `SELECT
		(SELECT estimated_size FROM duckdb_tables() WHERE table_name = ? AND schema_name = 'main' AND NOT temporary),
		(SELECT COALESCE(MAX(block_id), 0) FROM pragma_metadata_info()) > 2 * (SELECT used_blocks FROM pragma_database_size() WHERE database_name = current_database()),
		COUNT(*), COUNT(*) FILTER (WHERE recorded_at < ?)
		FROM `+shared.SpansTable, shared.SpansTable, cutoff).Scan(&stored, &metadataAtEnd, &live, &expired); err != nil {
		return fmt.Errorf("count: %w", err)
	}

	deleteOnly := func() error {
		if expired > 0 {
			removed, err := deleteExpiredSpans(ctx, db.TelemetryDB, cutoff)
			db.ReleaseDuckDBSpans(removed)
			if err != nil {
				return err
			}
			config.LogfContext(ctx, "Telemetry retention deleted %d expired spans without compacting", removed)
		}
		// A previous rebuild may have failed even if nothing expired this time.
		return ensureDuckDBSpansIndex(ctx, db.TelemetryDB)
	}

	stored = max(stored, live)
	dead := stored - live + expired
	lastSpansExpire := expired > 0 && expired == live
	if !lastSpansExpire && stalledCompaction.Load().unchanged(stored, dead) {
		return deleteOnly()
	}
	// A busy database or failed pass should be retried on the next tick.
	stalledCompaction.Store(nil)
	// Even a few dead rows can pin metadata at the end of the file.
	if !worthReclaiming(dead, stored) && !(metadataAtEnd && dead > 0) {
		return deleteOnly()
	}

	conn, resume, err := pauseDuckDBTelemetry(ctx)
	if err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		config.LogfContext(ctx, "Telemetry retention deferring span compaction until the next pass (%v)", err)
		return deleteOnly()
	}

	// Ingest can hold the budget lock while waiting for the pool. Return
	// every connection and let appenders resume before taking that lock.
	var removed int64
	defer func() { db.ReleaseDuckDBSpans(removed) }()
	defer resume()

	start := time.Now()
	removed, err = compactDuckDBSpans(ctx, conn, cutoff)
	if err != nil {
		return err
	}
	if err := conn.QueryRowContext(ctx, `SELECT
		(SELECT estimated_size FROM duckdb_tables() WHERE table_name = ? AND schema_name = 'main' AND NOT temporary), COUNT(*)
		FROM `+shared.SpansTable, shared.SpansTable).Scan(&stored, &live); err != nil {
		return fmt.Errorf("count after checkpoint: %w", err)
	}
	if err := moveDuckDBMigrations(ctx, conn); err != nil {
		return fmt.Errorf("relocate migration records: %w", err)
	}
	left := max(0, stored-live)
	if left >= dead {
		stalledCompaction.Store(&stalledSpanCompaction{db.TelemetryDB, stored, left})
	}
	config.LogfContext(ctx, "Telemetry retention deleted %d expired spans and compacted in %s (estimated dead rows %d -> %d)", removed, time.Since(start).Round(time.Millisecond), dead, left)
	return nil
}

func deleteExpiredSpans(ctx context.Context, conn duckDBExecer, cutoff string) (int64, error) {
	result, err := conn.ExecContext(ctx, "DELETE FROM "+shared.SpansTable+" WHERE recorded_at < ?", cutoff)
	if err != nil {
		return 0, fmt.Errorf("delete: %w", err)
	}
	return result.RowsAffected()
}

// DuckDB needs to change row IDs to reclaim space before surviving spans.
// Rebuild on the reserved connection before queued reads can take the pool.
func compactDuckDBSpans(ctx context.Context, conn *sql.Conn, cutoff string) (removed int64, err error) {
	defer func() {
		if indexErr := ensureDuckDBSpansIndex(context.WithoutCancel(ctx), conn); indexErr != nil {
			err = errors.Join(err, indexErr)
		}
	}()
	if _, err := conn.ExecContext(ctx, dropSpansIndex); err != nil {
		return 0, fmt.Errorf("drop index: %w", err)
	}
	removed, err = deleteExpiredSpans(ctx, conn, cutoff)
	if err != nil {
		return removed, err
	}

	// The first checkpoint can only write past the space it frees. The second one moves
	// those spans down, so the file can shrink.
	for range 2 {
		if err := moveLastDuckDBSpan(ctx, conn); err != nil {
			return removed, fmt.Errorf("move last span: %w", err)
		}
		if err := checkpointDuckDBFile(ctx, conn, "FORCE CHECKPOINT"); err != nil {
			return removed, err
		}
		var mostlyFree bool
		if err := conn.QueryRowContext(ctx, "SELECT total_blocks > 2 * used_blocks FROM pragma_database_size() WHERE database_name = current_database()").Scan(&mostlyFree); err != nil {
			return removed, fmt.Errorf("file size after checkpoint: %w", err)
		}
		if !mostlyFree {
			break
		}
	}
	return removed, nil
}

// moveLastDuckDBSpan writes one span again. A checkpoint rewrites a partly dead row group
// only when it can merge it with another one, and without new spans there may be no other.
func moveLastDuckDBSpan(ctx context.Context, conn *sql.Conn) error {
	var last sql.NullInt64
	if err := conn.QueryRowContext(ctx, "SELECT MAX(rowid) FROM "+shared.SpansTable).Scan(&last); err != nil || !last.Valid {
		return err
	}
	// Keep rollback synchronous with index restoration on this connection.
	tx, err := conn.BeginTx(context.WithoutCancel(ctx), nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, "INSERT INTO "+shared.SpansTable+" SELECT * FROM "+shared.SpansTable+" WHERE rowid = ?", last.Int64); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, "DELETE FROM "+shared.SpansTable+" WHERE rowid = ?", last.Int64); err != nil {
		return err
	}
	return tx.Commit()
}

// checkpointDuckDBFile turns metadata reuse off for the checkpoint. DuckDB cuts free
// blocks only off the end of the file, and reused metadata stays there.
func checkpointDuckDBFile(ctx context.Context, conn duckDBExecer, checkpoint string) error {
	if _, err := conn.ExecContext(ctx, "SET GLOBAL experimental_metadata_reuse = false"); err != nil {
		return fmt.Errorf("turn off metadata reuse: %w", err)
	}
	_, err := conn.ExecContext(ctx, checkpoint)
	if _, resetErr := conn.ExecContext(context.WithoutCancel(ctx), "RESET GLOBAL experimental_metadata_reuse"); err == nil {
		err = resetErr
	}
	if err != nil {
		return fmt.Errorf("checkpoint: %w", err)
	}
	return nil
}

// A span compaction can leave schema_migrations or its primary key at the
// end of a mostly free file. DuckDB does not show where the key is. Only
// try moving it after a compaction, never on every idle checkpoint.
func moveDuckDBMigrations(ctx context.Context, conn *sql.Conn) error {
	var total, used int64
	var ddl string
	if err := conn.QueryRowContext(ctx, `SELECT
		(SELECT total_blocks FROM pragma_database_size() WHERE database_name = current_database()),
		(SELECT used_blocks FROM pragma_database_size() WHERE database_name = current_database()),
		(SELECT sql FROM duckdb_tables() WHERE table_name = 'schema_migrations' AND schema_name = 'main' AND NOT temporary)`).Scan(&total, &used, &ddl); err != nil {
		return fmt.Errorf("locate schema_migrations: %w", err)
	}
	if total <= 2*used {
		return nil
	}
	tx, err := conn.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	for _, stmt := range []string{
		"CREATE TEMP TABLE applied_migrations AS SELECT * FROM main.schema_migrations",
		"DROP TABLE main.schema_migrations",
		ddl,
		"INSERT INTO main.schema_migrations SELECT * FROM applied_migrations",
		"DROP TABLE applied_migrations",
	} {
		if _, err := tx.ExecContext(ctx, stmt); err != nil {
			return fmt.Errorf("move schema_migrations: %w", err)
		}
	}
	return tx.Commit()
}

// Use one deadline for both waits. A query may need a second connection,
// and appenders use dedicated connections outside this pool.
func pauseDuckDBTelemetry(ctx context.Context) (*sql.Conn, func(), error) {
	waitCtx, cancel := context.WithTimeout(ctx, poolWait)
	defer cancel()
	var conns []*sql.Conn
	release := func() {
		for _, conn := range conns {
			conn.Close()
		}
		conns = nil
	}
	for range max(1, db.TelemetryDB.Stats().MaxOpenConnections) {
		conn, err := db.TelemetryDB.Conn(waitCtx)
		if err != nil {
			release()
			return nil, nil, fmt.Errorf("wait for running queries: %w", err)
		}
		conns = append(conns, conn)
	}
	if err := db.TelemetryIngestGate.LockContext(waitCtx); err != nil {
		release()
		return nil, nil, fmt.Errorf("wait for active appenders: %w", err)
	}
	return conns[0], func() {
		db.TelemetryIngestGate.Unlock()
		release()
	}, nil
}

var poolWait = 30 * time.Second

func worthReclaiming(dead, stored int64) bool {
	return dead >= duckDBRowGroupRows && float64(dead) >= spansReclaimShare*float64(stored)
}

// ensureDuckDBSpansIndex also runs at startup, in case the process died between the
// drop and the rebuild.
func ensureDuckDBSpansIndex(ctx context.Context, conn duckDBExecer) error {
	if _, err := conn.ExecContext(ctx, createSpansIndex); err != nil {
		err = fmt.Errorf("retention: create index on telemetry.%s failed: %w", shared.SpansTable, err)
		config.LogfContext(ctx, "WARNING %v", err)
		return err
	}
	return nil
}
