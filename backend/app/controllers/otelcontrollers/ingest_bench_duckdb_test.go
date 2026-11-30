//go:build telemetry_duckdb

package otelcontrollers

import (
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/migrations"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

const benchmarkStoreName = "duckdb"

func setupBenchmarkStore(b *testing.B, _ map[string]int) func(string) (int, error) {
	b.Helper()
	cfg := config.LoadFromEnv()
	cfg.DBType, cfg.SQLitePath = "sqlite", ":memory:"
	config.Init(cfg)
	if err := db.Init(); err != nil {
		b.Fatal(err)
	}
	b.Cleanup(func() {
		db.TelemetryDB.Close()
		db.DB.Close()
	})
	models.Init(db.Driver)
	if err := migrations.Run("sqlite"); err != nil {
		b.Fatal(err)
	}
	return countEmbeddedRows
}
