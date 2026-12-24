//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package retention

import (
	"context"
	"database/sql"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/migrations"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

// openTelemetryLikeTheServer goes through db.Init and the migrations, because the
// auto-vacuum mode depends on how the server itself creates the file.
func openTelemetryLikeTheServer(t *testing.T, dir string) (telemetryPath string) {
	t.Helper()
	prevConfig, prevDB, prevTelDB, prevDriver := config.Config, db.DB, db.TelemetryDB, db.Driver
	config.Config = &config.Cfg{DBType: "sqlite", SQLitePath: filepath.Join(dir, "traceway.db"), SQLiteCacheSizeMB: "16"}
	t.Cleanup(func() {
		config.Config, db.DB, db.TelemetryDB, db.Driver = prevConfig, prevDB, prevTelDB, prevDriver
	})
	if err := db.Init(); err != nil {
		t.Fatalf("db.Init: %v", err)
	}
	mainDB, telDB := db.DB, db.TelemetryDB
	t.Cleanup(func() {
		telDB.Close()
		mainDB.Close()
	})
	models.Init(db.Driver)
	if err := migrations.Run("sqlite"); err != nil {
		t.Fatalf("migrations: %v", err)
	}
	return filepath.Join(dir, "traceway_telemetry.db")
}

// Each row fills about one page.
func insertLogs(t *testing.T, rows int, when time.Time) {
	t.Helper()
	_, err := db.TelemetryDB.Exec(`INSERT INTO log_records (id, project_id, timestamp, body)
		WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < ?)
		SELECT i, 'p', ?, ? FROM n`, rows, when.UTC().Format(time.RFC3339Nano), strings.Repeat("x", 3800))
	if err != nil {
		t.Fatalf("insert logs: %v", err)
	}
}

func freePages(t *testing.T) int {
	t.Helper()
	var n int
	if err := db.TelemetryDB.QueryRow("PRAGMA freelist_count").Scan(&n); err != nil {
		t.Fatalf("freelist_count: %v", err)
	}
	return n
}

func fileSize(t *testing.T, path string) int64 {
	t.Helper()
	info, err := os.Stat(path)
	if err != nil {
		t.Fatalf("stat: %v", err)
	}
	return info.Size()
}

func checkpoint(t *testing.T) {
	t.Helper()
	if _, err := db.TelemetryDB.Exec("PRAGMA wal_checkpoint(TRUNCATE)"); err != nil {
		t.Fatalf("checkpoint: %v", err)
	}
}

func TestRunSQLiteRetention_ReturnsDiskSpace(t *testing.T) {
	path := openTelemetryLikeTheServer(t, t.TempDir())
	insertLogs(t, 2*vacuumPagesPerWrite+500, time.Now().AddDate(0, 0, -45))
	insertLogs(t, 10, time.Now())
	checkpoint(t)
	before := fileSize(t, path)

	runSQLiteRetention(context.Background(), 30)

	assertCount(t, db.TelemetryDB, "log_records", 10)
	if n := freePages(t); n != 0 {
		t.Errorf("%d free pages left in the file, want 0", n)
	}
	if after := fileSize(t, path); after > before/4 {
		t.Errorf("file went from %d to %d bytes, want it to shrink with its rows", before, after)
	}
}

func TestRunSQLiteRetention_FileWithoutAutoVacuumStillPrunes(t *testing.T) {
	dir := t.TempDir()
	old, err := sql.Open("sqlite", "file:"+filepath.Join(dir, "traceway_telemetry.db")+"?_pragma=journal_mode(WAL)")
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	if err := old.Ping(); err != nil {
		t.Fatalf("create: %v", err)
	}
	old.Close()
	path := openTelemetryLikeTheServer(t, dir)
	insertLogs(t, vacuumPagesPerWrite+500, time.Now().AddDate(0, 0, -45))
	insertLogs(t, 10, time.Now())
	checkpoint(t)
	before := fileSize(t, path)

	runSQLiteRetention(context.Background(), 30)

	assertCount(t, db.TelemetryDB, "log_records", 10)
	if n := freePages(t); n < vacuumPagesPerWrite {
		t.Errorf("%d free pages: the file was expected to have auto-vacuum off", n)
	}
	if after := fileSize(t, path); after < before {
		t.Errorf("file size shrank from %d to %d bytes without auto-vacuum", before, after)
	}

	if _, err := db.TelemetryDB.Exec("PRAGMA auto_vacuum = 2; VACUUM; PRAGMA wal_checkpoint(TRUNCATE)"); err != nil {
		t.Fatalf("convert: %v", err)
	}
	var autoVacuum int
	if err := db.TelemetryDB.QueryRow("PRAGMA auto_vacuum").Scan(&autoVacuum); err != nil {
		t.Fatalf("auto_vacuum: %v", err)
	}
	if autoVacuum != 2 {
		t.Errorf("auto_vacuum = %d after conversion, want 2", autoVacuum)
	}
	if n := freePages(t); n != 0 {
		t.Errorf("%d free pages left after conversion, want 0", n)
	}
	if after := fileSize(t, path); after > before/4 {
		t.Errorf("file size went from %d to %d bytes after conversion, want it to shrink", before, after)
	}
	assertCount(t, db.TelemetryDB, "log_records", 10)
}

func TestFreeTelemetryPages_StopsWhenCancelled(t *testing.T) {
	openTelemetryLikeTheServer(t, t.TempDir())
	insertLogs(t, 3*vacuumPagesPerWrite, time.Now())
	if _, err := db.TelemetryDB.Exec("DELETE FROM log_records"); err != nil {
		t.Fatalf("delete: %v", err)
	}

	// The pauses alone make a full run longer than this.
	ctx, cancel := context.WithTimeout(context.Background(), vacuumPause)
	defer cancel()
	freeTelemetryPages(ctx)

	if n := freePages(t); n == 0 {
		t.Error("every page was freed after the context ended")
	}
	freeTelemetryPages(context.Background())
	if n := freePages(t); n != 0 {
		t.Errorf("%d free pages left after the next run, want 0", n)
	}
}
