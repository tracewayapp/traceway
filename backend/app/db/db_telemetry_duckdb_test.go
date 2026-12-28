//go:build telemetry_duckdb

package db

import (
	"database/sql"
	"fmt"
	"path/filepath"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/memlimit"
)

func TestDuckDBMemoryLimit(t *testing.T) {
	const mb = 1024 * 1024
	container := memlimit.Memory{Bytes: 2048 * mb, Limited: true}
	tests := []struct {
		name        string
		setting     string
		memory      memlimit.Memory
		spans       int64
		want        string
		description string
	}{
		{"container", "", container, 0, "1024MiB", "1024MiB, sized from a cgroup memory limit of 2048 MB"},
		{"small container", "", memlimit.Memory{Bytes: 256 * mb, Limited: true}, 0, "128MiB", "128MiB, sized from a cgroup memory limit of 256 MB"},
		{"large host", "", memlimit.Memory{Bytes: 65536 * mb}, 0, "32768MiB", "32768MiB, sized from 65536 MB of host memory"},
		{"spans that fit in half", "", container, 10_000_000, "1024MiB", "1024MiB, sized from a cgroup memory limit of 2048 MB"},
		{"spans that need more than half", "", container, 15_000_000, "1287MiB", "1287MiB, sized from a cgroup memory limit of 2048 MB and raised from 1024MiB for the index of 15000000 spans"},
		{"spans that need more than 80%", "", container, 40_000_000, "1638MiB", "1638MiB, sized from a cgroup memory limit of 2048 MB and raised from 1024MiB for the index of 40000000 spans"},
		{"unknown memory", "", memlimit.Memory{}, 40_000_000, "", "DuckDB's default"},
		{"setting", " 1GB ", container, 40_000_000, "1GB", "1GB, set by DUCKDB_MEMORY_LIMIT"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			useConfig(t, &config.Cfg{DuckDBMemoryLimit: tt.setting})
			got, description := duckDBMemoryLimit(tt.memory, tt.spans)
			if got != tt.want || description != tt.description {
				t.Errorf("duckDBMemoryLimit = %q, %q, want %q, %q", got, description, tt.want, tt.description)
			}
		})
	}
}

func TestOpenDuckDB_MemoryLimit(t *testing.T) {
	previousDB, previousConnector := TelemetryDB, DuckDBConnector
	previousIsDuckDB, previousPath, previousStats := telemetryIsDuckDB, duckDBPath, telemetryEngineStatsFn
	t.Cleanup(func() {
		TelemetryDB, DuckDBConnector = previousDB, previousConnector
		telemetryIsDuckDB, duckDBPath, telemetryEngineStatsFn = previousIsDuckDB, previousPath, previousStats
	})

	const mb = 1024 * 1024
	useConfig(t, &config.Cfg{})
	useMemory(t, memlimit.Memory{Bytes: 256 * mb, Limited: true})

	tests := []struct {
		name        string
		setting     string
		spans       int
		deleted     int
		want        string
		description string
	}{
		{"new file", "", 0, 0, "128.0 MiB", "128MiB, sized from a cgroup memory limit of 256 MB"},
		{"few spans", "", 1000, 0, "128.0 MiB", "128MiB, sized from a cgroup memory limit of 256 MB"},
		{"many spans", "", 1_600_000, 0, "137.0 MiB", "137MiB, sized from a cgroup memory limit of 256 MB and raised from 128MiB for the index of 1600000 spans"},
		{"many spans that retention deleted", "", 1_600_000, 1_500_000, "128.0 MiB", "128MiB, sized from a cgroup memory limit of 256 MB"},
		{"many spans with a setting", "100MiB", 1_600_000, 0, "100.0 MiB", "100MiB, set by DUCKDB_MEMORY_LIMIT"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "telemetry.duckdb")
			if tt.spans > 0 {
				file, err := sql.Open("duckdb", path)
				if err != nil {
					t.Fatalf("create the file: %v", err)
				}
				for _, statement := range []string{
					fmt.Sprintf("CREATE TABLE spans_v2 AS SELECT range AS trace_key FROM range(%d)", tt.spans),
					"CREATE INDEX idx_spans_v2_trace_key ON spans_v2(trace_key)",
					fmt.Sprintf("DELETE FROM spans_v2 WHERE trace_key < %d", tt.deleted),
					"CHECKPOINT",
				} {
					if _, err := file.Exec(statement); err != nil {
						t.Fatalf("%s: %v", statement, err)
					}
				}
				if err := file.Close(); err != nil {
					t.Fatalf("close the file: %v", err)
				}
			}
			config.Config.DuckDBMemoryLimit = tt.setting

			description, err := openDuckDB(path)
			if err != nil {
				t.Fatalf("openDuckDB: %v", err)
			}
			defer TelemetryDB.Close()
			if description != tt.description {
				t.Errorf("description = %q, want %q", description, tt.description)
			}
			var limit string
			if err := TelemetryDB.QueryRow("SELECT current_setting('memory_limit')").Scan(&limit); err != nil {
				t.Fatalf("read memory_limit: %v", err)
			}
			if limit != tt.want {
				t.Errorf("memory_limit = %s, want %s", limit, tt.want)
			}
		})
	}
}
