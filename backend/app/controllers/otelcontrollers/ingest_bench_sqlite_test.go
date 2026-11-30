//go:build !telemetry_ch && !telemetry_duckdb && !transactional_pg

package otelcontrollers

import (
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
)

const benchmarkStoreName = "sqlite"

func setupBenchmarkStore(b *testing.B, _ map[string]int) func(string) (int, error) {
	dbtest.SetupSQLite(b)
	return countEmbeddedRows
}

func BenchmarkSQLiteMetricPointInsert(b *testing.B) {
	dbtest.SetupSQLite(b)
	points := make([]models.MetricPoint, 256)
	for i := range points {
		points[i] = models.MetricPoint{
			ProjectId: testProjectId, Name: "system.cpu.utilization", Value: float64(i) / 256,
			RecordedAt: time.Unix(1700000000, int64(i)), Tags: map[string]string{"server_name": "host", "state": "idle"},
		}
	}
	b.ReportAllocs()
	for b.Loop() {
		if err := telemetry.MetricPointRepository.InsertAsync(b.Context(), points); err != nil {
			b.Fatal(err)
		}
	}
	b.ReportMetric(float64(len(points)*b.N)/b.Elapsed().Seconds(), "points/s")
	var stored int
	if err := db.TelemetryDB.QueryRow("SELECT COUNT(*) FROM metric_points").Scan(&stored); err != nil || stored != b.N*len(points) {
		b.Fatalf("stored %d points, want %d, err=%v", stored, b.N*len(points), err)
	}
}
