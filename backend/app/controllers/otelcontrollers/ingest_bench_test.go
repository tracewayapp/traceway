//go:build !telemetry_ch && !telemetry_duckdb && !transactional_pg

package otelcontrollers

import (
	"bytes"
	"compress/gzip"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	logspb "go.opentelemetry.io/proto/otlp/logs/v1"
	"google.golang.org/protobuf/proto"
)

func BenchmarkOTLPLogIngest(b *testing.B) {
	gin.SetMode(gin.TestMode)
	const batchSize = 256
	records := make([]*logspb.LogRecord, batchSize)
	for i := range records {
		records[i] = eventRecord("", time.Unix(1700000000, int64(i)), strKV("http.route", "/checkout"))
		records[i].Body = strKV("body", fmt.Sprintf("Finished processing order %d", i)).Value
		records[i].SeverityText = "INFO"
	}
	raw, err := proto.Marshal(eventLogs([]*commonpb.KeyValue{strKV("service.name", "shop")}, records...))
	if err != nil {
		b.Fatal(err)
	}
	var compressed bytes.Buffer
	w := gzip.NewWriter(&compressed)
	if _, err := w.Write(raw); err != nil {
		b.Fatal(err)
	}
	if err := w.Close(); err != nil {
		b.Fatal(err)
	}

	for _, stage := range []string{"decode", "sqlite"} {
		for _, encoding := range []string{"plain", "gzip"} {
			b.Run(stage+"/"+encoding, func(b *testing.B) {
				r := gin.New()
				handler := func(c *gin.Context) {
					req, n, err := decodeLogsRequest(c)
					if err != nil || n != len(raw) {
						b.Errorf("decode returned %d bytes, err=%v", n, err)
						return
					}
					if got := len(req.ResourceLogs[0].ScopeLogs[0].LogRecords); got != batchSize {
						b.Errorf("decoded %d records, want %d", got, batchSize)
					}
				}
				if stage == "sqlite" {
					dbtest.SetupSQLite(b)
					handler = OtelController.ExportLogs
				}
				r.POST("/api/otel/v1/logs", func(c *gin.Context) {
					c.Set(middleware.ProjectIdContextKey, testProjectId)
				}, PrefetchBody, middleware.IngestAdmission, handler)
				body := raw
				if encoding == "gzip" {
					body = compressed.Bytes()
				}
				b.ReportAllocs()
				b.ResetTimer()
				b.RunParallel(func(pb *testing.PB) {
					for pb.Next() {
						req := httptest.NewRequest(http.MethodPost, "/api/otel/v1/logs", bytes.NewReader(body))
						req.Header.Set("Content-Type", "application/x-protobuf")
						if encoding == "gzip" {
							req.Header.Set("Content-Encoding", "gzip")
						}
						rec := httptest.NewRecorder()
						r.ServeHTTP(rec, req)
						if rec.Code != http.StatusOK {
							b.Errorf("export returned %d", rec.Code)
							return
						}
					}
				})
				b.StopTimer()
				b.ReportMetric(float64(batchSize*b.N)/b.Elapsed().Seconds(), "records/s")
				if stage == "sqlite" {
					var stored int
					if err := db.TelemetryDB.QueryRow("SELECT COUNT(*) FROM log_records").Scan(&stored); err != nil || stored != b.N*batchSize {
						b.Fatalf("stored %d records, want %d, err=%v", stored, b.N*batchSize, err)
					}
				}
			})
		}
	}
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
