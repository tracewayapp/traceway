package retention

import (
	"context"
	"database/sql"
	"fmt"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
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

// pruneDuckDBSpans drops the index around the delete, because a DuckDB checkpoint
// frees deleted rows only in tables without one.
func pruneDuckDBSpans(ctx context.Context, cutoff string) (err error) {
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
	deleteExpired := func(conn duckDBExecer) (int64, error) {
		result, err := conn.ExecContext(ctx, "DELETE FROM "+shared.SpansTable+" WHERE recorded_at < ?", cutoff)
		if err != nil {
			return 0, err
		}
		return result.RowsAffected()
	}
	deleteOnly := func() error {
		removed, err := deleteExpired(db.TelemetryDB)
		db.ReleaseDuckDBSpans(removed)
		return err
	}
	dead := max(stored-live, 0) + expired
	// A failed rebuild is retried here even when this pass will not compact.
	_ = ensureDuckDBSpansIndex(ctx)
	// While the index exists, the metadata of dead rows does not move either and can hold the end of the file.
	if !worthReclaiming(dead, live+dead-expired) && !(metadataAtEnd && dead > 0) {
		if expired > 0 {
			if err := deleteOnly(); err != nil {
				return err
			}
		}
		config.LogfContext(ctx, "Telemetry retention deleted %d expired spans. %d of %d stored spans are dead now, too few to free their space in this pass", expired, dead, live+dead-expired)
		return ensureDuckDBSpansIndex(ctx)
	}

	// A checkpoint keeps the rows a running query can still see, and later ones do not
	// come back for them.
	conn, release, err := holdTelemetryPool(ctx)
	if err != nil {
		config.LogfContext(ctx, "Telemetry retention could not free the space of %d expired spans, the next pass tries again: %v", dead, err)
		if err := deleteOnly(); err != nil {
			return err
		}
		return ensureDuckDBSpansIndex(ctx)
	}
	defer release()
	db.TelemetryIngestGate.Lock()
	defer db.TelemetryIngestGate.Unlock()

	start := time.Now()
	if _, err := conn.ExecContext(ctx, dropSpansIndex); err != nil {
		return fmt.Errorf("drop index: %w", err)
	}
	var removed int64
	defer func() {
		// Ingest that raises the memory limit locks the budget and then waits for the
		// pool, so the pool has to go first.
		release()
		db.ReleaseDuckDBSpans(removed)
		if indexErr := ensureDuckDBSpansIndex(context.WithoutCancel(ctx)); err == nil {
			err = indexErr
		}
	}()
	if removed, err = deleteExpired(conn); err != nil {
		return fmt.Errorf("delete: %w", err)
	}
	// The first checkpoint can only write past the space it frees. The second one moves
	// those spans down, so the file can shrink.
	for range 2 {
		if err := moveLastDuckDBSpan(ctx, conn); err != nil {
			return fmt.Errorf("move last span: %w", err)
		}
		if err := checkpointDuckDBFile(ctx, conn, "FORCE CHECKPOINT"); err != nil {
			return err
		}
		var mostlyFree bool
		if err := conn.QueryRowContext(ctx, "SELECT total_blocks > 2 * used_blocks FROM pragma_database_size() WHERE database_name = current_database()").Scan(&mostlyFree); err != nil {
			return fmt.Errorf("file size after checkpoint: %w", err)
		}
		if !mostlyFree {
			break
		}
	}
	var left int64
	if err := conn.QueryRowContext(ctx, `SELECT
		(SELECT estimated_size FROM duckdb_tables() WHERE table_name = ? AND schema_name = 'main' AND NOT temporary) - COUNT(*)
		FROM `+shared.SpansTable, shared.SpansTable).Scan(&left); err != nil {
		return fmt.Errorf("count after checkpoint: %w", err)
	}
	config.LogfContext(ctx, "Telemetry retention freed %d of %d expired spans in %s", dead-max(left, 0), dead, time.Since(start).Round(time.Millisecond))
	return nil
}

// moveLastDuckDBSpan writes one span again. A checkpoint rewrites a partly dead row group
// only when it can merge it with another one, and without new spans there may be no other.
func moveLastDuckDBSpan(ctx context.Context, conn *sql.Conn) error {
	var last sql.NullInt64
	if err := conn.QueryRowContext(ctx, "SELECT MAX(rowid) FROM "+shared.SpansTable).Scan(&last); err != nil || !last.Valid {
		return err
	}
	tx, err := conn.BeginTx(ctx, nil)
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

// moveDuckDBMigrations rewrites schema_migrations when most of the file is free. Its rows
// or its primary key can hold the end of the file, and DuckDB does not show where the key is.
func moveDuckDBMigrations(ctx context.Context) error {
	var total, used int64
	var ddl string
	if err := db.TelemetryDB.QueryRowContext(ctx, `SELECT
		(SELECT total_blocks FROM pragma_database_size() WHERE database_name = current_database()),
		(SELECT used_blocks FROM pragma_database_size() WHERE database_name = current_database()),
		(SELECT sql FROM duckdb_tables() WHERE table_name = 'schema_migrations' AND schema_name = 'main' AND NOT temporary)`).Scan(&total, &used, &ddl); err != nil {
		return fmt.Errorf("locate schema_migrations: %w", err)
	}
	if total <= 2*used {
		return nil
	}
	tx, err := db.TelemetryDB.BeginTx(ctx, nil)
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

// holdTelemetryPool gives up after poolWait, because a query that needs a second
// connection would never finish.
func holdTelemetryPool(ctx context.Context) (*sql.Conn, func(), error) {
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
	return conns[0], release, nil
}

var poolWait = 30 * time.Second

func worthReclaiming(dead, stored int64) bool {
	return dead >= duckDBRowGroupRows && float64(dead) >= spansReclaimShare*float64(stored)
}

// ensureDuckDBSpansIndex also runs at startup, in case the process died between the
// drop and the rebuild.
func ensureDuckDBSpansIndex(ctx context.Context) error {
	if _, err := db.TelemetryDB.ExecContext(ctx, createSpansIndex); err != nil {
		err = fmt.Errorf("retention: create index on telemetry.%s failed: %w", shared.SpansTable, err)
		traceway.CaptureExceptionContext(ctx, err)
		return err
	}
	return nil
}
