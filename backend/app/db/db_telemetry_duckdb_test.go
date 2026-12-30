//go:build telemetry_duckdb

package db

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"path/filepath"
	"sync"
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

func preserveDuckDB(t *testing.T) {
	t.Helper()
	previousDB, previousConnector, previousBudget := TelemetryDB, DuckDBConnector, indexBudget
	previousIsDuckDB, previousPath, previousStats := telemetryIsDuckDB, duckDBPath, telemetryEngineStatsFn
	t.Cleanup(func() {
		TelemetryDB, DuckDBConnector, indexBudget = previousDB, previousConnector, previousBudget
		telemetryIsDuckDB, duckDBPath, telemetryEngineStatsFn = previousIsDuckDB, previousPath, previousStats
	})
}

func TestOpenDuckDB_MemoryLimit(t *testing.T) {
	preserveDuckDB(t)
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
			if tt.setting != "" {
				if err := PrepareDuckDBRetention(t.Context()); err != nil {
					t.Fatalf("explicit limit must skip index counts: %v", err)
				}
				if err := ReserveDuckDBSpans(t.Context(), 5_000_000); err != nil {
					t.Fatal(err)
				}
			}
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
			var background bool
			if err := TelemetryDB.QueryRow("SELECT current_setting('allocator_background_threads')").Scan(&background); err != nil {
				t.Fatal(err)
			}
			if background != (tt.setting == "") {
				t.Errorf("allocator_background_threads = %t with DUCKDB_MEMORY_LIMIT=%q", background, tt.setting)
			}
		})
	}
}

func TestDuckDBMemoryLimitTracksGrowth(t *testing.T) {
	preserveDuckDB(t)
	useConfig(t, &config.Cfg{})
	useMemory(t, memlimit.Memory{Bytes: 256 << 20, Limited: true})
	if _, err := openDuckDB(""); err != nil {
		t.Fatal(err)
	}
	defer TelemetryDB.Close()

	check := func(want string) {
		t.Helper()
		var got string
		if err := TelemetryDB.QueryRow("SELECT current_setting('memory_limit')").Scan(&got); err != nil {
			t.Fatal(err)
		}
		if got != want {
			t.Fatalf("memory_limit = %s, want %s", got, want)
		}
	}

	cancelled, cancel := context.WithCancel(t.Context())
	cancel()
	if err := ReserveDuckDBSpans(cancelled, 2_500_000); !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled raise: %v", err)
	}
	check("128.0 MiB")

	var wg sync.WaitGroup
	for range 16 {
		wg.Go(func() {
			if err := ReserveDuckDBSpans(t.Context(), 100_000); err != nil {
				t.Error(err)
			}
		})
	}
	wg.Wait()
	check("144.0 MiB")

	ReleaseDuckDBSpans(1_500_000)
	check("144.0 MiB")
	if err := ReserveDuckDBSpans(t.Context(), 1_500_000); err != nil {
		t.Fatal(err)
	}
	check("144.0 MiB")
	if err := ReserveDuckDBSpans(t.Context(), 900_000); err != nil {
		t.Fatal(err)
	}
	check("204.0 MiB")
}

func TestDuckDBRetentionBudget(t *testing.T) {
	for _, tt := range []struct {
		name                                      string
		spans, sessions, stacks, reasons, buckets int
		want                                      string
	}{
		{"small tables", 100, 100, 100, 100, 100, "256.0 MiB"},
		{"recording reasons have two indexes", 0, 0, 0, 1_600_000, 0, "390.0 MiB"},
		{"sessions, stacks and SLOs", 0, 900_000, 900_000, 0, 900_000, "329.0 MiB"},
		{"combined with spans", 2_000_000, 0, 0, 600_000, 0, "318.0 MiB"},
		{"cap", 0, 0, 0, 3_000_000, 0, "409.0 MiB"},
	} {
		t.Run(tt.name, func(t *testing.T) {
			preserveDuckDB(t)
			useConfig(t, &config.Cfg{})
			useMemory(t, memlimit.Memory{Bytes: 512 << 20, Limited: true})
			if _, err := openDuckDB(""); err != nil {
				t.Fatal(err)
			}
			defer TelemetryDB.Close()
			if err := ReserveDuckDBSpans(t.Context(), int64(tt.spans)); err != nil {
				t.Fatal(err)
			}
			for table, rows := range map[string]int{
				"sessions": tt.sessions, "profiling_stacks": tt.stacks,
				"session_recording_reasons": tt.reasons, "slo_buckets": tt.buckets,
			} {
				if _, err := TelemetryDB.Exec(fmt.Sprintf("CREATE VIEW %s AS SELECT * FROM range(%d)", table, rows)); err != nil {
					t.Fatal(err)
				}
			}
			for range 2 {
				if err := PrepareDuckDBRetention(t.Context()); err != nil {
					t.Fatal(err)
				}
				var got string
				if err := TelemetryDB.QueryRow("SELECT current_setting('memory_limit')").Scan(&got); err != nil {
					t.Fatal(err)
				}
				if got != tt.want {
					t.Fatalf("memory_limit = %s, want %s", got, tt.want)
				}
			}
		})
	}
}

func TestDuckDBSpanGrowthUsesLatestRetentionCounts(t *testing.T) {
	preserveDuckDB(t)
	useConfig(t, &config.Cfg{})
	useMemory(t, memlimit.Memory{Bytes: 512 << 20, Limited: true})
	if _, err := openDuckDB(""); err != nil {
		t.Fatal(err)
	}
	defer TelemetryDB.Close()
	for _, table := range []string{"sessions", "profiling_stacks", "slo_buckets"} {
		if _, err := TelemetryDB.Exec("CREATE VIEW " + table + " AS SELECT * FROM range(0)"); err != nil {
			t.Fatal(err)
		}
	}
	if err := ReserveDuckDBSpans(t.Context(), 2_000_000); err != nil {
		t.Fatal(err)
	}
	for _, tt := range []struct {
		reasons, additionalSpans int64
		want                     string
	}{
		{500_000, 1_000_000, "379.0 MiB"},
		{0, 100_000, "379.0 MiB"},
	} {
		if _, err := TelemetryDB.Exec(fmt.Sprintf("CREATE OR REPLACE VIEW session_recording_reasons AS SELECT * FROM range(%d)", tt.reasons)); err != nil {
			t.Fatal(err)
		}
		if err := PrepareDuckDBRetention(t.Context()); err != nil {
			t.Fatal(err)
		}
		if err := ReserveDuckDBSpans(t.Context(), tt.additionalSpans); err != nil {
			t.Fatal(err)
		}
		var got string
		if err := TelemetryDB.QueryRow("SELECT current_setting('memory_limit')").Scan(&got); err != nil {
			t.Fatal(err)
		}
		if got != tt.want {
			t.Fatalf("with %d recording reasons and %d more spans, memory_limit = %s, want %s", tt.reasons, tt.additionalSpans, got, tt.want)
		}
	}
}
