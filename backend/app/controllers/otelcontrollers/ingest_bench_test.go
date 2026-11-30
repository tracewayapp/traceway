//go:build !telemetry_ch && !telemetry_duckdb && !transactional_pg

package otelcontrollers

import (
	"bytes"
	"compress/gzip"
	"encoding/binary"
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
	resourcepb "go.opentelemetry.io/proto/otlp/resource/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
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
	benchmarkOTLPIngest(b, "/api/otel/v1/logs", raw, batchSize, "records/s", func(c *gin.Context) (int, int, error) {
		req, n, err := decodeLogsRequest(c)
		if err != nil {
			return 0, n, err
		}
		return len(req.ResourceLogs[0].ScopeLogs[0].LogRecords), n, nil
	}, OtelController.ExportLogs, map[string]int{"log_records": batchSize})
}

func BenchmarkOTLPTraceIngest(b *testing.B) {
	gin.SetMode(gin.TestMode)
	const traces, spansPerTrace = 16, 16
	var spans []*tracepb.Span
	for i := range traces {
		traceID := make([]byte, 16)
		binary.BigEndian.PutUint64(traceID[8:], uint64(i+1))
		rootID := binary.BigEndian.AppendUint64(nil, 1)
		for j := range spansPerTrace {
			start := uint64(1700000000000000000 + i*100000000 + j*1000000)
			span := &tracepb.Span{
				TraceId: traceID, SpanId: binary.BigEndian.AppendUint64(nil, uint64(j+1)), ParentSpanId: rootID,
				Kind: tracepb.Span_SPAN_KIND_CLIENT, Name: "SELECT orders",
				StartTimeUnixNano: start, EndTimeUnixNano: start + 500000,
				Attributes: []*commonpb.KeyValue{strKV("db.system.name", "postgresql"), strKV("db.operation.name", "SELECT")},
			}
			if j == 0 {
				span.ParentSpanId, span.Kind, span.Name = nil, tracepb.Span_SPAN_KIND_SERVER, "GET /orders"
				span.EndTimeUnixNano = start + 16000000
				span.Attributes = []*commonpb.KeyValue{strKV("http.request.method", "GET"), strKV("http.route", "/orders")}
			}
			spans = append(spans, span)
		}
	}
	req := spanRequest(spans...)
	req.ResourceSpans[0].Resource = &resourcepb.Resource{Attributes: []*commonpb.KeyValue{strKV("service.name", "shop")}}
	req.ResourceSpans[0].ScopeSpans[0].Scope = &commonpb.InstrumentationScope{Name: "shop/tracing"}
	raw, err := proto.Marshal(req)
	if err != nil {
		b.Fatal(err)
	}
	benchmarkOTLPIngest(b, "/api/otel/v1/traces", raw, len(spans), "spans/s", func(c *gin.Context) (int, int, error) {
		req, n, err := decodeTraceRequest(c)
		if err != nil {
			return 0, n, err
		}
		return len(req.ResourceSpans[0].ScopeSpans[0].Spans), n, nil
	}, OtelController.ExportTraces, map[string]int{"spans_v2": len(spans), "endpoints_v2": traces})
}

func benchmarkOTLPIngest(b *testing.B, path string, raw []byte, batchSize int, unit string, decode func(*gin.Context) (int, int, error), export gin.HandlerFunc, rowsPerBatch map[string]int) {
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
					got, n, err := decode(c)
					if err != nil || n != len(raw) {
						b.Errorf("decode returned %d bytes, err=%v", n, err)
						return
					}
					if got != batchSize {
						b.Errorf("decoded %d records, want %d", got, batchSize)
					}
				}
				if stage == "sqlite" {
					dbtest.SetupSQLite(b)
					handler = export
				}
				r.POST(path, func(c *gin.Context) {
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
						req := httptest.NewRequest(http.MethodPost, path, bytes.NewReader(body))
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
				b.ReportMetric(float64(batchSize*b.N)/b.Elapsed().Seconds(), unit)
				if stage == "sqlite" {
					for table, count := range rowsPerBatch {
						var stored int
						if err := db.TelemetryDB.QueryRow("SELECT COUNT(*) FROM " + table).Scan(&stored); err != nil || stored != b.N*count {
							b.Fatalf("%s stored %d, want %d, err=%v", table, stored, b.N*count, err)
						}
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
