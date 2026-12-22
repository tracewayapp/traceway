//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package retention

import (
	"context"
	"database/sql"
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
)

// openTelemetryFile opens the databases the way the server does and returns the telemetry file.
func openTelemetryFile(t *testing.T, dir string) string {
	t.Helper()
	prevConfig, prevDB, prevTelDB, prevDriver := config.Config, db.DB, db.TelemetryDB, db.Driver
	config.Config = &config.Cfg{DBType: "sqlite", SQLitePath: filepath.Join(dir, "traceway.db"), SQLiteCacheSizeMB: "8"}
	if err := db.Init(); err != nil {
		t.Fatalf("init: %v", err)
	}
	t.Cleanup(func() {
		db.TelemetryDB.Close()
		db.DB.Close()
		config.Config, db.DB, db.TelemetryDB, db.Driver = prevConfig, prevDB, prevTelDB, prevDriver
	})
	return filepath.Join(dir, "traceway_telemetry.db")
}

// fillWithOldRows stores 60 MB of expired rows, more than one vacuum batch.
func fillWithOldRows(t *testing.T) {
	t.Helper()
	for _, tgt := range telemetryRetentionTargets {
		ddl := fmt.Sprintf("CREATE TABLE %s (id TEXT, project_id TEXT, %s DATETIME NOT NULL, body BLOB)", tgt.table, tgt.column)
		if _, err := db.TelemetryDB.Exec(ddl); err != nil {
			t.Fatalf("ddl %s: %v", tgt.table, err)
		}
	}
	old := time.Now().UTC().AddDate(0, 0, -45).Format(time.RFC3339Nano)
	if _, err := db.TelemetryDB.Exec(`WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 15000)
		INSERT INTO endpoints (recorded_at, body) SELECT ?, zeroblob(4000) FROM n`, old); err != nil {
		t.Fatalf("insert: %v", err)
	}
	if _, err := db.TelemetryDB.Exec("PRAGMA wal_checkpoint(TRUNCATE)"); err != nil {
		t.Fatalf("checkpoint: %v", err)
	}
}

func fileSize(t *testing.T, path string) int64 {
	t.Helper()
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	return info.Size()
}

func freePages(t *testing.T) int64 {
	t.Helper()
	var n int64
	if err := db.TelemetryDB.QueryRow("PRAGMA freelist_count").Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n
}

func TestRunSQLiteRetention_ShrinksTheFile(t *testing.T) {
	path := openTelemetryFile(t, t.TempDir())
	fillWithOldRows(t)
	before := fileSize(t, path)

	runSQLiteRetention(context.Background(), 30)

	assertCount(t, db.TelemetryDB, "endpoints", 0)
	if n := freePages(t); n != 0 {
		t.Errorf("free pages after retention = %d, want 0", n)
	}
	if after := fileSize(t, path); after > before/10 {
		t.Errorf("file size went from %d to %d bytes, want it to shrink", before, after)
	}
}

func TestRunSQLiteRetention_FileWithoutAutoVacuum(t *testing.T) {
	dir := t.TempDir()
	old, err := sql.Open("sqlite", "file:"+filepath.Join(dir, "traceway_telemetry.db")+"?_pragma=journal_mode(WAL)")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := old.Exec("CREATE TABLE created_by_an_older_version (id INTEGER)"); err != nil {
		t.Fatal(err)
	}
	old.Close()

	path := openTelemetryFile(t, dir)
	fillWithOldRows(t)
	before := fileSize(t, path)

	runSQLiteRetention(context.Background(), 30)

	assertCount(t, db.TelemetryDB, "endpoints", 0)
	if after := fileSize(t, path); after != before {
		t.Errorf("file size went from %d to %d bytes, want it unchanged", before, after)
	}

	// The conversion described in docs/pages/server/sqlite.mdx.
	if _, err := db.TelemetryDB.Exec("PRAGMA auto_vacuum = 2; VACUUM; PRAGMA wal_checkpoint(TRUNCATE)"); err != nil {
		t.Fatalf("convert: %v", err)
	}
	if after := fileSize(t, path); after > before/10 {
		t.Errorf("file size went from %d to %d bytes after the conversion, want it to shrink", before, after)
	}
}
