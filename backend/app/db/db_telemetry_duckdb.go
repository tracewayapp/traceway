//go:build telemetry_duckdb

package db

import (
	"context"
	"database/sql"
	"fmt"
	"net/url"
	"os"
	"strings"

	"github.com/duckdb/duckdb-go/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db/dbtrace"
	"github.com/tracewayapp/traceway/backend/v2/app/memlimit"
)

// DuckDBConnector is retained so repositories can open a dedicated driver.Conn
// for the Appender bulk-insert API, which is not reachable through database/sql.
var DuckDBConnector *duckdb.Connector

var duckDBPath string

const duckDBMaxReadConns = 4

// duckDBMemoryLimit returns the limit to set, empty for DuckDB's own, and a
// description for the startup log.
//
// The default is half of the memory. DuckDB takes 80%, which leaves too little for
// what it allocates outside the limit: about 1 GB for each query that computes
// percentiles over 20 million rows. The limit also has to hold the index of
// spans_v2. DuckDB cannot evict what a write changed in it, and when a retention
// delete runs out of memory the database can become unusable. A file with
// more spans than half can hold gets more, up to DuckDB's 80%.
func duckDBMemoryLimit(memory memlimit.Memory, spans int64) (limit, description string) {
	if set := strings.TrimSpace(config.Config.DuckDBMemoryLimit); set != "" {
		return set, set + ", set by DUCKDB_MEMORY_LIMIT"
	}
	if memory.Bytes == 0 {
		return "", "DuckDB's default"
	}
	half := max(memory.MB()/2, 1)
	if raised := duckDBLimitMiB(memory.MB(), spans*duckDBSpanIndexBytes); raised > half {
		limit = fmt.Sprintf("%dMiB", raised)
		return limit, fmt.Sprintf("%s, sized from %s and raised from %dMiB for the index of %d spans", limit, memory, half, spans)
	}
	limit = fmt.Sprintf("%dMiB", half)
	return limit, limit + ", sized from " + memory.String()
}

func initTelemetryDB() error {
	if config.Config.DBType != "sqlite" {
		return nil
	}

	path := config.Config.SQLitePath
	if path == "" {
		path = "./traceway.db"
	}

	telemetryPath := strings.TrimSuffix(path, ".db") + "_telemetry.duckdb"
	if path == ":memory:" {
		telemetryPath = ""
	}
	limit, err := openDuckDB(telemetryPath)
	if err != nil {
		return err
	}
	place := "at " + telemetryPath
	if telemetryPath == "" {
		place = "in memory"
	}
	config.Logf("DuckDB telemetry database opened %s (memory limit: %s)", place, limit)

	return nil
}

// openDuckDB returns the description of the memory limit it set.
func openDuckDB(path string) (description string, err error) {
	q := url.Values{}
	// Safe to drop: every telemetry read query has an explicit ORDER BY.
	q.Set("preserve_insertion_order", "false")
	memory := memlimit.Detect()
	limit, description := duckDBMemoryLimit(memory, 0)
	automatic := memory.Bytes > 0 && strings.TrimSpace(config.Config.DuckDBMemoryLimit) == ""
	if automatic {
		// Ingest moves between OS threads. Without background purging,
		// idle allocator arenas can retain more than the buffer budget.
		q.Set("allocator_background_threads", "true")
	}
	if limit != "" {
		q.Set("memory_limit", limit)
	}
	if v := strings.TrimSpace(config.Config.DuckDBThreads); v != "" {
		q.Set("threads", v)
	}
	if v := strings.TrimSpace(config.Config.DuckDBCheckpointThreshold); v != "" {
		q.Set("checkpoint_threshold", v)
	}
	dsn := path + "?" + q.Encode()

	connector, err := duckdb.NewConnector(dsn, nil)
	if err != nil {
		return "", fmt.Errorf("failed to open duckdb at %s: %w", path, err)
	}

	d := sql.OpenDB(dbtrace.WrapConnector(connector, dbtrace.Options{System: "duckdb", Namespace: "telemetry"}))
	defer func() {
		if err != nil {
			_ = d.Close()
		}
	}()
	d.SetMaxOpenConns(duckDBMaxReadConns)
	d.SetMaxIdleConns(duckDBMaxReadConns)
	if err := d.Ping(); err != nil {
		return "", fmt.Errorf("failed to ping duckdb at %s: %w", path, err)
	}

	var budget *duckDBIndexBudget
	if automatic {
		// The index stays on disk until the first write.
		spans, err := duckDBStoredSpans(d)
		if err != nil {
			return "", fmt.Errorf("failed to count the spans in duckdb at %s: %w", path, err)
		}
		budget = &duckDBIndexBudget{memoryMiB: memory.MB(), limitMiB: duckDBLimitMiB(memory.MB(), spans*duckDBSpanIndexBytes), spans: spans}
		if raised, why := duckDBMemoryLimit(memory, spans); raised != limit {
			if _, err := d.Exec("SET GLOBAL memory_limit = '" + raised + "'"); err != nil {
				return "", fmt.Errorf("failed to raise the memory limit of duckdb at %s: %w", path, err)
			}
			description = why
		}
	}

	indexBudget = budget
	DuckDBConnector = connector
	TelemetryDB = d
	telemetryIsDuckDB = true
	duckDBPath = path
	telemetryEngineStatsFn = duckDBEngineStats
	return description, nil
}

// duckDBStoredSpans counts the rows, because DuckDB's own estimate keeps counting
// the ones retention deleted. The table is missing before the first migration.
func duckDBStoredSpans(d *sql.DB) (int64, error) {
	var tables, spans int64
	if err := d.QueryRow("SELECT COUNT(*) FROM duckdb_tables() WHERE table_name = 'spans_v2'").Scan(&tables); err != nil || tables == 0 {
		return 0, err
	}
	err := d.QueryRow("SELECT COUNT(*) FROM spans_v2").Scan(&spans)
	return spans, err
}

func duckDBEngineStats(ctx context.Context) TelemetryEngineStats {
	var s TelemetryEngineStats
	if fi, err := os.Stat(duckDBPath); err == nil {
		s.DBSizeBytes = fi.Size()
	}
	if fi, err := os.Stat(duckDBPath + ".wal"); err == nil {
		s.WALSizeBytes = fi.Size()
	}
	var mem int64
	if err := TelemetryDB.QueryRowContext(ctx, "SELECT COALESCE(CAST(SUM(memory_usage_bytes) AS BIGINT), 0) FROM duckdb_memory()").Scan(&mem); err == nil {
		s.MemoryUsedBytes = mem
	}
	st := TelemetryDB.Stats()
	s.ReadPoolInUse = st.InUse
	s.ReadPoolWaitCount = st.WaitCount
	s.ReadPoolWaitMs = st.WaitDuration.Milliseconds()
	return s
}
