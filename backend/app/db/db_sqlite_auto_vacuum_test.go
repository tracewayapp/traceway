//go:build !transactional_pg || (!telemetry_ch && !telemetry_duckdb)

package db

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"
)

const autoVacuumIncremental = 2

func openTelemetryFile(t *testing.T, path string) *sql.DB {
	t.Helper()
	d, err := openSQLite(path, true)
	if err != nil {
		t.Fatalf("openSQLite: %v", err)
	}
	t.Cleanup(func() { d.Close() })
	return d
}

func readPragma[T any](t *testing.T, d *sql.DB, name string) T {
	t.Helper()
	var value T
	if err := d.QueryRow("PRAGMA " + name).Scan(&value); err != nil {
		t.Fatalf("PRAGMA %s: %v", name, err)
	}
	return value
}

func TestOpenSQLite_NewTelemetryFileHasIncrementalAutoVacuum(t *testing.T) {
	path := filepath.Join(t.TempDir(), "telemetry.db")

	for _, open := range []string{"created", "reopened"} {
		d := openTelemetryFile(t, path)
		if got := readPragma[int](t, d, "auto_vacuum"); got != autoVacuumIncremental {
			t.Errorf("%s: auto_vacuum = %d, want %d", open, got, autoVacuumIncremental)
		}
		if got := readPragma[string](t, d, "journal_mode"); got != "wal" {
			t.Errorf("%s: journal_mode = %q, want wal", open, got)
		}
		if err := d.Close(); err != nil {
			t.Fatalf("%s: close: %v", open, err)
		}
	}
}

func TestOpenSQLite_NewConnectionReadsWhileWriteLockIsHeld(t *testing.T) {
	d := openTelemetryFile(t, filepath.Join(t.TempDir(), "telemetry.db"))
	if _, err := d.Exec("CREATE TABLE probe (id INTEGER)"); err != nil {
		t.Fatalf("create table: %v", err)
	}

	ctx := context.Background()
	writer, err := d.Conn(ctx)
	if err != nil {
		t.Fatalf("writer connection: %v", err)
	}
	defer writer.Close()
	if _, err := writer.ExecContext(ctx, "BEGIN IMMEDIATE"); err != nil {
		t.Fatalf("take write lock: %v", err)
	}
	defer writer.ExecContext(ctx, "ROLLBACK")

	// The writer holds the pool's only connection, so this read opens a new one.
	var n int
	if err := d.QueryRowContext(ctx, "SELECT count(*) FROM probe").Scan(&n); err != nil {
		t.Fatalf("read on a new connection: %v", err)
	}
}

func TestOpenSQLite_ExistingFileWithoutAutoVacuumKeepsItsRows(t *testing.T) {
	path := filepath.Join(t.TempDir(), "telemetry.db")
	old, err := sql.Open("sqlite", "file:"+path+"?_pragma=journal_mode(WAL)")
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	if _, err := old.Exec("CREATE TABLE probe (id INTEGER); INSERT INTO probe VALUES (1), (2)"); err != nil {
		t.Fatalf("seed: %v", err)
	}
	if err := old.Close(); err != nil {
		t.Fatalf("close: %v", err)
	}

	d := openTelemetryFile(t, path)
	if got := readPragma[int](t, d, "auto_vacuum"); got != 0 {
		t.Errorf("auto_vacuum = %d, want the file's own 0", got)
	}
	var n int
	if err := d.QueryRow("SELECT count(*) FROM probe").Scan(&n); err != nil || n != 2 {
		t.Errorf("rows = %d, err = %v, want 2 rows", n, err)
	}
}
