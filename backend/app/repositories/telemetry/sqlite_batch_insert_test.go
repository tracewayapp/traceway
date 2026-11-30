//go:build !telemetry_ch && !telemetry_duckdb

package telemetry

import (
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

func TestSQLiteLogBatchRollsBackEarlierStatements(t *testing.T) {
	setupTestDB(t)
	if _, err := db.TelemetryDB.Exec("CREATE UNIQUE INDEX test_log_id ON log_records(id)"); err != nil {
		t.Fatal(err)
	}
	project := uuid.New()
	records := make([]models.LogRecord, 257)
	for i := range records {
		records[i] = makeLogRecord(project, 9, "received", time.Now().UTC())
	}
	records[len(records)-1].Id = records[0].Id
	if err := LogRecordRepository.InsertAsync(t.Context(), records); err == nil {
		t.Fatal("expected duplicate log id at end of batch to fail")
	}
	if n := moveOverRowCount(t, "log_records"); n != 0 {
		t.Fatalf("failed insert left %d rows behind", n)
	}
	records[len(records)-1].Id = uuid.New()
	if err := LogRecordRepository.InsertAsync(t.Context(), records); err != nil {
		t.Fatal(err)
	}
	if n := moveOverRowCount(t, "log_records"); n != int64(len(records)) {
		t.Fatalf("retry stored %d rows, want %d", n, len(records))
	}
}

func TestSQLiteSpanBatchCanSkipAnEntireStatement(t *testing.T) {
	setupTestDB(t)
	project, trace := uuid.New(), uuid.New()
	var spans []models.OtelSpan
	var valid int
	for i := range 50 {
		span := canonicalSpan(project, trace, uuid.New(), nil)
		if i < 20 || i == 23 || i == 49 {
			span.SpanId = "invalid"
		} else {
			valid++
		}
		spans = append(spans, span)
	}
	rejected, err := OtelSpanRepository.InsertWithRejections(t.Context(), spans)
	if err != nil || len(rejected) != len(spans)-valid {
		t.Fatalf("got %d rejections and error %v, want %d rejections", len(rejected), err, len(spans)-valid)
	}
	for _, owner := range rejected {
		if owner.ProjectId != project || owner.TraceId != spans[0].TraceId || owner.SpanId != "invalid" {
			t.Fatalf("wrong rejected owner: %+v", owner)
		}
	}
	if n := moveOverRowCount(t, "spans_v2"); n != int64(valid) {
		t.Fatalf("stored %d spans, want %d", n, valid)
	}
}
