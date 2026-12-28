//go:build !transactional_pg || (!telemetry_ch && !telemetry_duckdb)

package db

import (
	"path/filepath"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/memlimit"
)

func useConfig(t *testing.T, cfg *config.Cfg) {
	t.Helper()
	previous := config.Config
	config.Config = cfg
	t.Cleanup(func() { config.Config = previous })
}

func useMemory(t *testing.T, memory memlimit.Memory) {
	t.Helper()
	previous := memlimit.Detect
	memlimit.Detect = func() memlimit.Memory { return memory }
	t.Cleanup(func() { memlimit.Detect = previous })
}

func TestTelemetryCacheMB(t *testing.T) {
	const mb = 1024 * 1024
	container := func(size int64) memlimit.Memory { return memlimit.Memory{Bytes: size * mb, Limited: true} }
	tests := []struct {
		name    string
		setting string
		memory  memlimit.Memory
		want    int64
		source  string
	}{
		{"512 MB container", "", container(512), 16, "sized from a cgroup memory limit of 512 MB"},
		{"1 GB container", "", container(1024), 32, "sized from a cgroup memory limit of 1024 MB"},
		{"small host", "", memlimit.Memory{Bytes: 957 * mb}, 29, "sized from 957 MB of host memory"},
		{"large host", "", memlimit.Memory{Bytes: 65536 * mb}, 64, "sized from 65536 MB of host memory"},
		{"tiny container", "", container(64), 4, "sized from a cgroup memory limit of 64 MB"},
		{"unknown memory", "", memlimit.Memory{}, 64, "sized from an unknown amount of memory"},
		{"setting above the default", " 512 ", container(1024), 512, "set by SQLITE_CACHE_SIZE_MB"},
		{"setting below the default", "2", container(1024), 2, "set by SQLITE_CACHE_SIZE_MB"},
		{"not a number", "32MB", container(1024), 32, "sized from a cgroup memory limit of 1024 MB"},
		{"zero", "0", container(1024), 32, "sized from a cgroup memory limit of 1024 MB"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			useConfig(t, &config.Cfg{SQLiteCacheSizeMB: tt.setting})
			got, source := telemetryCacheMB(tt.memory)
			if got != tt.want || source != tt.source {
				t.Errorf("telemetryCacheMB = %d, %q, want %d, %q", got, source, tt.want, tt.source)
			}
		})
	}
}

func TestOpenSQLite_TelemetryCacheSize(t *testing.T) {
	useConfig(t, &config.Cfg{})
	useMemory(t, memlimit.Memory{Bytes: 1 << 30, Limited: true})

	for setting, want := range map[string]int64{"": 32, "7": 7} {
		config.Config.SQLiteCacheSizeMB = setting
		d := openTelemetryFile(t, filepath.Join(t.TempDir(), "telemetry.db"))
		if got := readPragma[int64](t, d, "cache_size"); got != -want*1024 {
			t.Errorf("SQLITE_CACHE_SIZE_MB=%q gives cache_size %d, want %d", setting, got, -want*1024)
		}
	}
}
