//go:build !transactional_pg || (!telemetry_ch && !telemetry_duckdb)

package db

import (
	"database/sql"
	"fmt"
	"os"
	"strings"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db/dbtrace"
	"github.com/tracewayapp/traceway/backend/v2/app/memlimit"
	_ "modernc.org/sqlite"
)

const telemetryMaxOpenConns = 4

// The caches cost up to 8 times the size of one: every connection has its own, and
// the driver keeps each 4 KB page in an 8 KB slot. 1/32 of the memory therefore
// keeps them within a quarter of it. A bigger cache than the maximum gains little,
// because the kernel caches the database file as well.
const (
	telemetryCacheMemoryShare  = 32
	minDefaultTelemetryCacheMB = 4
	maxDefaultTelemetryCacheMB = 64
)

// telemetryCacheMB returns the page cache of one connection and, for the startup
// log, where the value comes from.
func telemetryCacheMB(memory memlimit.Memory) (int64, string) {
	if config.Config != nil {
		const bytesPerMB = 1024 * 1024
		if set := config.SizeMB(config.Config.SQLiteCacheSizeMB, 0) / bytesPerMB; set > 0 {
			return set, "set by SQLITE_CACHE_SIZE_MB"
		}
	}
	size := int64(maxDefaultTelemetryCacheMB)
	if memory.Bytes > 0 {
		size = min(max(memory.MB()/telemetryCacheMemoryShare, minDefaultTelemetryCacheMB), size)
	}
	return size, "sized from " + memory.String()
}

// Pragmas go on the DSN (modernc.org/sqlite supports `_pragma=name(value)`)
// rather than via db.Exec because Exec only configures the first pooled
// connection — once SetMaxOpenConns goes above 1 new connections would
// otherwise boot without the pragmas applied.
func openSQLite(path string, telemetry bool) (*sql.DB, error) {
	var dsn string
	if path == ":memory:" {
		dsn = path
	} else {
		params := []string{
			"_pragma=journal_mode(WAL)",
			"_pragma=busy_timeout(5000)",
		}
		if telemetry {
			if err := createWithAutoVacuum(path); err != nil {
				return nil, fmt.Errorf("failed to create sqlite at %s: %w", path, err)
			}
			cacheMB, _ := telemetryCacheMB(memlimit.Detect())
			params = append(params,
				"_pragma=synchronous(NORMAL)",
				fmt.Sprintf("_pragma=cache_size(-%d)", cacheMB*1024),
				"_pragma=temp_store(MEMORY)",
				"_pragma=mmap_size(1073741824)",
				"_pragma=wal_autocheckpoint(50000)",
			)
		} else {
			params = append(params, "_pragma=foreign_keys(ON)")
		}
		dsn = "file:" + path + "?" + strings.Join(params, "&")
	}

	namespace := "main"
	if telemetry {
		namespace = "telemetry"
	}
	d, err := dbtrace.Open("sqlite", dsn, dbtrace.Options{System: "sqlite", Namespace: namespace})
	if err != nil {
		return nil, fmt.Errorf("failed to open sqlite at %s: %w", path, err)
	}
	if err := d.Ping(); err != nil {
		return nil, fmt.Errorf("failed to ping sqlite at %s: %w", path, err)
	}

	if path == ":memory:" {
		if !telemetry {
			if _, err := d.Exec("PRAGMA foreign_keys = ON"); err != nil {
				return nil, fmt.Errorf("failed to enable foreign keys: %w", err)
			}
		}
		if _, err := d.Exec("PRAGMA journal_mode = WAL"); err != nil {
			return nil, fmt.Errorf("failed to set WAL mode: %w", err)
		}
	}

	if path == ":memory:" {
		d.SetMaxOpenConns(1)
	} else if telemetry {
		// WAL allows concurrent readers; SQLite still serializes writes at the
		// file level and busy_timeout absorbs short contention windows.
		d.SetMaxOpenConns(telemetryMaxOpenConns)
	} else {
		d.SetMaxOpenConns(1)
	}
	return d, nil
}

// createWithAutoVacuum creates the file with incremental auto-vacuum on, which
// lets retention give deleted pages back to the disk. SQLite takes the mode only
// while the file is empty, so this runs before anything switches it to WAL. The
// mode is kept in the file, and it must not become a DSN pragma: setting it takes
// the write lock, so a read that opens a new pooled connection during a long
// retention delete would fail with SQLITE_BUSY.
func createWithAutoVacuum(path string) error {
	if info, err := os.Stat(path); err == nil && info.Size() > 0 {
		return nil
	}
	d, err := sql.Open("sqlite", "file:"+path+"?_pragma=busy_timeout(5000)")
	if err != nil {
		return err
	}
	defer d.Close()
	_, err = d.Exec("PRAGMA auto_vacuum = incremental")
	return err
}
