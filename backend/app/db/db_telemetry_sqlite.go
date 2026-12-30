//go:build !telemetry_ch && !telemetry_duckdb

package db

import (
	"database/sql"
	"strings"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/memlimit"
)

func initTelemetryDB() error {
	if config.Config.DBType != "sqlite" {
		return nil
	}

	path := config.Config.SQLitePath
	if path == "" {
		path = "./traceway.db"
	}

	telemetryPath := strings.TrimSuffix(path, ".db") + "_telemetry.db"
	if path == ":memory:" {
		telemetryPath = ":memory:"
	}
	telDB, err := openSQLite(telemetryPath, true)
	if err != nil {
		return err
	}
	TelemetryDB = telDB
	if telemetryPath == ":memory:" {
		config.Logf("SQLite telemetry database opened in memory")
		return nil
	}
	cacheMB, from := telemetryCacheMB(memlimit.Detect())
	config.Logf("SQLite telemetry database opened at %s (page cache: %d MB per connection, up to %d connections, %s)", telemetryPath, cacheMB, telemetryMaxOpenConns, from)
	warnWithoutAutoVacuum(telDB, telemetryPath)

	return nil
}

// Files created before createWithAutoVacuum existed have auto-vacuum off, and only
// a full VACUUM can turn it on. That rewrites the file, so it is left to the operator.
func warnWithoutAutoVacuum(d *sql.DB, path string) {
	var autoVacuum, freeBytes int64
	err := d.QueryRow("SELECT auto_vacuum, freelist_count * page_size FROM pragma_auto_vacuum, pragma_freelist_count, pragma_page_size").Scan(&autoVacuum, &freeBytes)
	if err != nil {
		config.Logf("WARNING: could not read the free space of %s: %v", path, err)
		return
	}
	if autoVacuum == 0 {
		config.Logf("WARNING: %s was created without auto-vacuum, so the file does not shrink when retention deletes rows (%d MB unused now). Convert it once: https://docs.tracewayapp.com/server/sqlite#reclaiming-disk-space", path, freeBytes/(1024*1024))
	}
}
